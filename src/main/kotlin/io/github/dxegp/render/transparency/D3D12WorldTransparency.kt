package io.github.dxegp.render.transparency

import com.mojang.blaze3d.framegraph.FrameGraphBuilder
import com.mojang.blaze3d.resource.RenderTargetDescriptor
import com.mojang.blaze3d.resource.RenderTargetDescriptor.TextureProperties
import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.renderpearl.api.GpuFormat
import com.mojang.renderpearl.api.commands.RenderPass
import com.mojang.renderpearl.api.commands.RenderPassDescriptor
import com.mojang.renderpearl.api.pipeline.RenderPipeline
import com.mojang.renderpearl.api.textures.FilterMode
import com.mojang.renderpearl.api.textures.GpuTextureView
import io.github.dxegp.mixin.transparency.TransparentCloudsAccess
import io.github.dxegp.diagnostics.D3D12RenderProf
import io.github.dxegp.diagnostics.D3D12RenderProf.GpuPoint
import io.github.dxegp.mixin.transparency.TransparentLayersAccess
import io.github.dxegp.mixin.transparency.WorldTransparencyAccess
import net.minecraft.client.CloudStatus
import net.minecraft.client.renderer.LevelRenderer
import net.minecraft.client.renderer.LevelTargetBundle
import net.minecraft.client.renderer.RenderPipelines
import net.minecraft.client.renderer.chunk.ChunkSectionLayerGroup
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher
import net.minecraft.client.renderer.oit.OitRenderPassProvider
import net.minecraft.client.renderer.oit.OitStage
import net.minecraft.client.renderer.texture.TextureAtlas
import net.minecraft.util.ARGB
import net.neoforged.neoforge.client.event.RenderLevelStageEvent
import net.neoforged.neoforge.common.NeoForge
import org.joml.Vector4f

internal class D3D12WorldTransparency(
    private val renderer: LevelRenderer,
    sections: ChunkSectionsToRender,
    private val features: FeatureRenderDispatcher.PreparedFrame,
) {
    companion object {
        private val boundsClear = TextureProperties(Vector4f(-Float.MAX_VALUE, 0f, 0f, 0f), GpuFormat.RGBA32_FLOAT)
        private val clippedBounds = TextureProperties(null, GpuFormat.RGBA32_FLOAT)
        private val sumClear = TextureProperties(Vector4f(0f), GpuFormat.RGBA16_FLOAT)
        private val depthCopy = TextureProperties(null, GpuFormat.D32_FLOAT)

        fun declare(frame: FrameGraphBuilder, targets: LevelTargetBundle, width: Int, height: Int) {
            check(targets.transmittance.size == 2) { "OIT requires eight depth bins" }
            val sums = RenderTargetDescriptor(width, height, sumClear, null)
            val depth = RenderTargetDescriptor(width, height, null, depthCopy)
            targets.depthBounds = frame.createInternal("dxegp_bounds", RenderTargetDescriptor(width, height, boundsClear, null))
            targets.depthBoundsCulled = frame.createInternal("dxegp_clipped", RenderTargetDescriptor(width, height, clippedBounds, null))
            targets.transmittance[0] = frame.createInternal("dxegp_bins_near", sums)
            targets.transmittance[1] = frame.createInternal("dxegp_bins_far", sums)
            targets.accumulate = frame.createInternal("dxegp_radiance", sums)
            targets.oitTerrainWithWaterPatchDepth = frame.createInternal("dxegp_water_depth", depth)
            targets.oitCloudDepth = frame.createInternal("dxegp_cloud_depth", depth)
        }
    }

    private val world = renderer as WorldTransparencyAccess
    private val layers = sections as TransparentLayersAccess
    private val state = world.D3D12LevelState()
    private val camera = state.cameraRenderState
    private val options = world.D3D12OptionsState()
    private val targets = world.D3D12Targets()
    private val main = targets.main.get()
    private val depth = requireNotNull(main.depthTextureView)
    private val bounds = requireNotNull(targets.depthBounds.get().colorTextureView)
    private val clipped = requireNotNull(targets.depthBoundsCulled.get().colorTextureView)
    private val bins = Array(2) { requireNotNull(targets.transmittance[it].get().colorTextureView) }
    private val radiance = requireNotNull(targets.accumulate.get().colorTextureView)
    private val waterDepth = if (features.hasAnyWaterMask())
        requireNotNull(targets.oitTerrainWithWaterPatchDepth.get().depthTextureView) else null
    private val cloudDepth = if (options.cloudStatus != CloudStatus.OFF && ARGB.alpha(state.cloudColor) > 0)
        requireNotNull(targets.oitCloudDepth.get().depthTextureView) else null
    private val atlas = world.D3D12Textures().getTexture(TextureAtlas.LOCATION_BLOCKS).textureView
    private val nearest = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST)
    private val encoder = RenderSystem.getDevice().createCommandEncoder()

    fun draw() {
        D3D12RenderProf.markGpu(GpuPoint.OPAQUE)
        waterDepth?.let(::drawWaterMask)
        for (stage in OitStage.entries) {
            if (waterDepth != null) {
                stagePass(stage, waterDepth).use { drawTerrain(stage, it) }
            }
            stagePass(stage, depth).use { pass ->
                if (waterDepth == null) drawTerrain(stage, pass)
                drawFeatures(stage, pass)
            }
            if (stage == OitStage.DEPTH_BOUNDS) {
                clipBounds()
                waterDepth?.let(::drawWaterMask)
            }
            if (cloudDepth != null) drawClouds(stage, cloudDepth)
            D3D12RenderProf.markGpu(when (stage) {
                OitStage.DEPTH_BOUNDS -> GpuPoint.BOUNDS
                OitStage.TRANSMITTANCE -> GpuPoint.TRANSMITTANCE
                OitStage.ACCUMULATE -> GpuPoint.ACCUMULATE
            })
        }
        val output = RenderPassDescriptor.builder { "D3D12 OIT composite" }
            .withColorAttachment(requireNotNull(main.colorTextureView)).withDepthAttachment(depth).build()
        encoder.createRenderPass(output).use { pass ->
            RenderSystem.bindDefaultUniforms(pass)
            pass.setUniform("Sampler0", radiance, nearest)
            pass.setUniform("DepthBoundsSampler", clipped, nearest)
            bindBins(pass)
            pass.fullscreen(RenderPipelines.OIT_COMPOSITE)
        }
        D3D12RenderProf.markGpu(GpuPoint.COMPOSITE)
    }

    private fun stagePass(stage: OitStage, surface: GpuTextureView): RenderPass {
        val descriptor = RenderPassDescriptor.builder { stage.name }.withDepthAttachment(surface)
        when (stage) {
            OitStage.DEPTH_BOUNDS -> descriptor.withColorAttachment(if (surface === cloudDepth) clipped else bounds)
            OitStage.TRANSMITTANCE -> bins.forEach { descriptor.withColorAttachment(it) }
            OitStage.ACCUMULATE -> descriptor.withColorAttachment(radiance)
        }
        val pass = encoder.createRenderPass(descriptor.build())
        try {
            RenderSystem.bindDefaultUniforms(pass)
            if (stage != OitStage.DEPTH_BOUNDS) pass.setUniform("DepthBoundsSampler", clipped, nearest)
            if (stage == OitStage.ACCUMULATE) bindBins(pass)
            return pass
        } catch (failure: Throwable) {
            pass.close()
            throw failure
        }
    }

    private fun bindBins(pass: RenderPass) {
        pass.setUniform("Coeff0", bins[0], nearest)
        pass.setUniform("Coeff1", bins[1], nearest)
    }

    private fun drawTerrain(stage: OitStage, pass: RenderPass) {
        layers.D3D12DrawLayers(ChunkSectionLayerGroup.TRANSLUCENT.layers(), world.D3D12LayerSampler(), pass,
            atlas, world.D3D12GameRenderer().lightmap(), RenderPipelines.OIT_TERRAIN.getPipeline(stage),
            RenderPipelines.OIT_TERRAIN_MULTIDRAW.getPipeline(stage))
    }

    private fun drawFeatures(stage: OitStage, pass: RenderPass) {
        features.executeOit(stage, pass)
        world.D3D12Border().renderOit(state.worldBorderRenderState, camera.pos, options.renderDistance * 16.0, stage, pass)
        if (state.customWeatherEffectRenderer?.renderSnowAndRainOit(state, state.weatherRenderState,
                camera.pos, stage, pass) != true) {
            world.D3D12Weather().renderOit(stage, state.weatherRenderState, pass)
        }
        NeoForge.EVENT_BUS.post(RenderLevelStageEvent.OitTranslucent(renderer, state, stage, null,
            camera.viewRotationMatrix, world.D3D12VisibleSections(), pass))
    }

    private fun drawClouds(stage: OitStage, surface: GpuTextureView) {
        val custom = state.customCloudsRenderer
        if (custom != null) {
            val params = OitRenderPassProvider.Parameters(clipped, bins, radiance, depth)
            if (custom.renderCloudsOit(state, options.cloudStatus, camera.viewRotationMatrix, stage, depth, params)) return
        }
        val clouds = world.D3D12Clouds() as TransparentCloudsAccess
        if (clouds.D3D12CloudTexture() == null || clouds.D3D12CloudQuadCount() == 0) return
        val pipelines = if (options.cloudStatus == CloudStatus.FANCY) RenderPipelines.OIT_CLOUDS else RenderPipelines.OIT_FLAT_CLOUDS
        stagePass(stage, surface).use { pass ->
            if (stage == OitStage.DEPTH_BOUNDS) {
                pass.setUniform("InSampler", depth, nearest)
                pass.fullscreen(RenderPipelines.BLIT_DEPTH_DURING_DEPTH_BOUNDS)
            }
            clouds.D3D12DrawClouds(pass, pipelines.getPipeline(stage))
        }
    }

    private fun drawWaterMask(surface: GpuTextureView) {
        val descriptor = RenderPassDescriptor.builder { "D3D12 OIT water mask" }.withDepthAttachment(surface).build()
        encoder.createRenderPass(descriptor).use { pass ->
            RenderSystem.bindDefaultUniforms(pass)
            pass.setUniform("InSampler", depth, nearest)
            pass.fullscreen(RenderPipelines.BLIT_DEPTH)
            features.executeWaterMask(pass)
        }
    }

    private fun clipBounds() {
        val descriptor = RenderPassDescriptor.builder { "D3D12 OIT clip" }
            .withColorAttachment(clipped).withDepthAttachment(depth).build()
        encoder.createRenderPass(descriptor).use { pass ->
            RenderSystem.bindDefaultUniforms(pass)
            pass.setUniform("InSampler", bounds, nearest)
            pass.fullscreen(RenderPipelines.BLIT_DEPTH_BOUNDS)
            pass.setUniform("DepthBoundsSampler", bounds, nearest)
            pass.fullscreen(RenderPipelines.OIT_DEPTH_BOUNDS_CULL)
        }
    }

    private fun RenderPass.fullscreen(pipeline: RenderPipeline) {
        setPipeline(RenderSystem.getCompiledPipeline(pipeline))
        draw(3, 1, 0, 0)
    }
}
