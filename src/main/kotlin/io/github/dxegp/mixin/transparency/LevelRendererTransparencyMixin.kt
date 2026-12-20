package io.github.dxegp.mixin.transparency

import com.llamalad7.mixinextras.injector.ModifyExpressionValue
import com.llamalad7.mixinextras.injector.wrapoperation.Operation
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation
import com.llamalad7.mixinextras.sugar.Local
import com.mojang.blaze3d.framegraph.FrameGraphBuilder
import com.mojang.renderpearl.api.commands.RenderPass
import com.mojang.renderpearl.api.pipeline.RenderPipeline
import com.mojang.renderpearl.api.textures.GpuSampler
import com.mojang.renderpearl.api.textures.GpuTextureView
import io.github.dxegp.d3d12.device.isD3D12BackendActive
import io.github.dxegp.render.transparency.D3D12WorldTransparency
import it.unimi.dsi.fastutil.objects.ObjectArrayList
import net.minecraft.client.renderer.CloudRenderer
import net.minecraft.client.renderer.GameRenderer
import net.minecraft.client.renderer.LevelRenderer
import net.minecraft.client.renderer.LevelTargetBundle
import net.minecraft.client.renderer.WeatherEffectRenderer
import net.minecraft.client.renderer.WorldBorderRenderer
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher
import net.minecraft.client.renderer.state.OptionsRenderState
import net.minecraft.client.renderer.state.level.LevelRenderState
import net.minecraft.client.renderer.texture.TextureManager
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.gen.Accessor
import org.spongepowered.asm.mixin.gen.Invoker
import org.spongepowered.asm.mixin.injection.At

@Mixin(LevelRenderer::class)
interface WorldTransparencyAccess {
    @Accessor("gameRenderer") fun D3D12GameRenderer(): GameRenderer
    @Accessor("textureManager") fun D3D12Textures(): TextureManager
    @Accessor("targets") fun D3D12Targets(): LevelTargetBundle
    @Accessor("levelRenderState") fun D3D12LevelState(): LevelRenderState
    @Accessor("optionsRenderState") fun D3D12OptionsState(): OptionsRenderState
    @Accessor("chunkLayerSampler") fun D3D12LayerSampler(): GpuSampler
    @Accessor("cloudRenderer") fun D3D12Clouds(): CloudRenderer
    @Accessor("weatherEffectRenderer") fun D3D12Weather(): WeatherEffectRenderer
    @Accessor("worldBorderRenderer") fun D3D12Border(): WorldBorderRenderer
    @Accessor("visibleSections") fun D3D12VisibleSections(): ObjectArrayList<SectionRenderDispatcher.RenderSection>
}

@Mixin(ChunkSectionsToRender::class)
interface TransparentLayersAccess {
    @Invoker("renderLayers")
    fun D3D12DrawLayers(layers: Array<ChunkSectionLayer>, sampler: GpuSampler, pass: RenderPass,
        atlas: GpuTextureView, lightmap: GpuTextureView, direct: RenderPipeline, multiDraw: RenderPipeline)
}

@Mixin(CloudRenderer::class)
interface TransparentCloudsAccess {
    @Accessor("texture") fun D3D12CloudTexture(): CloudRenderer.TextureData?
    @Accessor("quadCount") fun D3D12CloudQuadCount(): Int
    @Invoker("render") fun D3D12DrawClouds(pass: RenderPass, pipeline: RenderPipeline)
}

@Mixin(LevelRenderer::class)
abstract class LevelRendererTransparencyMixin {
    @ModifyExpressionValue(method = ["render"], at = [At(value = "INVOKE", ordinal = 1,
        target = "Lnet/minecraft/client/renderer/GameRenderer;useImprovedTransparency()Z")], require = 1, allow = 1)
    private fun D3D12DeclareTransparency(original: Boolean, @Local frame: FrameGraphBuilder,
        @Local(ordinal = 0) width: Int, @Local(ordinal = 1) height: Int): Boolean {
        if (!isD3D12BackendActive()) return original
        D3D12WorldTransparency.declare(frame, (this as WorldTransparencyAccess).D3D12Targets(), width, height)
        return false
    }

    @WrapOperation(method = ["lambda\$addMainPass\$0"], remap = false, require = 1, allow = 1,
        at = [At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/LevelRenderer;executeOit(" +
            "Lnet/minecraft/client/renderer/chunk/ChunkSectionsToRender;" +
            "Lnet/minecraft/client/renderer/feature/FeatureRenderDispatcher\$PreparedFrame;)V")])
    private fun D3D12DrawTransparency(renderer: LevelRenderer, sections: ChunkSectionsToRender,
        features: FeatureRenderDispatcher.PreparedFrame, original: Operation<Any?>) {
        if (!isD3D12BackendActive()) {
            original.call(renderer, sections, features)
            return
        }
        D3D12WorldTransparency(renderer, sections, features).draw()
    }
}
