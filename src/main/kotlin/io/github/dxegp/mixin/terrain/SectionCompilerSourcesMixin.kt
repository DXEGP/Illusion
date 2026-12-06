package io.github.dxegp.mixin.terrain

import com.llamalad7.mixinextras.injector.ModifyReturnValue
import com.llamalad7.mixinextras.injector.wrapoperation.Operation
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation
import com.llamalad7.mixinextras.sugar.Local
import com.llamalad7.mixinextras.sugar.Share
import com.llamalad7.mixinextras.sugar.ref.LocalRef
import com.mojang.blaze3d.vertex.BufferBuilder
import com.mojang.blaze3d.vertex.VertexConsumer
import io.github.dxegp.d3d12.device.isD3D12BackendActive
import io.github.dxegp.render.terrain.mesh.D3D12TerrainLayerSources
import io.github.dxegp.render.terrain.mesh.D3D12TerrainSource
import io.github.dxegp.render.terrain.mesh.selectSource
import io.github.dxegp.render.terrain.mesh.captureModelOutput
import io.github.dxegp.render.terrain.mesh.D3D12CompiledGeometryResult
import io.github.dxegp.render.terrain.mesh.D3D12SectionGeometry
import net.minecraft.client.renderer.block.BlockAndTintGetter
import net.minecraft.client.renderer.block.BlockQuadOutput
import net.minecraft.client.renderer.block.FluidRenderer
import net.minecraft.client.renderer.block.ModelBlockRenderer
import net.minecraft.client.renderer.block.dispatch.BlockStateModel
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import net.minecraft.client.renderer.chunk.RenderSectionRegion
import net.minecraft.client.renderer.chunk.SectionCompiler
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.material.FluidState
import net.neoforged.neoforge.client.event.AddSectionGeometryEvent
import net.neoforged.neoforge.client.fluid.CustomFluidRenderer
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.ModifyVariable
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable
import java.util.function.Function

private const val COMPILE = "compile(Lnet/minecraft/core/SectionPos;Lnet/minecraft/client/renderer/chunk/RenderSectionRegion;" +
    "Lcom/mojang/blaze3d/vertex/VertexSorting;Lnet/minecraft/client/renderer/SectionBufferBuilderPack;" +
    "Ljava/util/List;)Lnet/minecraft/client/renderer/chunk/SectionCompiler\$Results;"

@Mixin(SectionCompiler::class)
abstract class SectionCompilerSourcesMixin {
    @ModifyVariable(method = [COMPILE], at = [At("STORE")], index = 13, require = 1, allow = 1)
    private fun D3D12ModelOutput(output: BlockQuadOutput, @Local(index = 12) layers: Map<ChunkSectionLayer, BufferBuilder>,
        @Share("terrainSources") capture: LocalRef<D3D12TerrainLayerSources.Capture?>): BlockQuadOutput =
        capture.get()?.captureModelOutput(output, layers, null) ?: output

    @ModifyVariable(method = [COMPILE], at = [At("STORE")], index = 14, require = 1, allow = 1)
    private fun D3D12OpaqueModelOutput(output: BlockQuadOutput, @Local(index = 12) layers: Map<ChunkSectionLayer, BufferBuilder>,
        @Share("terrainSources") capture: LocalRef<D3D12TerrainLayerSources.Capture?>): BlockQuadOutput =
        capture.get()?.captureModelOutput(output, layers, ChunkSectionLayer.SOLID) ?: output

    @Inject(method = [COMPILE], at = [At("HEAD")])
    private fun D3D12BeginTerrainSources(callback: CallbackInfoReturnable<SectionCompiler.Results>,
        @Share("terrainSources") capture: LocalRef<D3D12TerrainLayerSources.Capture?>) {
        if (isD3D12BackendActive()) capture.set(D3D12TerrainLayerSources.Capture())
    }

    @WrapOperation(method = [COMPILE], at = [At(value = "INVOKE", target =
        "Lnet/minecraft/client/renderer/block/ModelBlockRenderer;tesselateBlock(Lnet/minecraft/client/renderer/block/BlockQuadOutput;" +
            "FFFLnet/minecraft/client/renderer/block/BlockAndTintGetter;Lnet/minecraft/core/BlockPos;" +
            "Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/client/renderer/block/dispatch/BlockStateModel;J)V")])
    private fun D3D12RecordBlockModel(renderer: ModelBlockRenderer, output: BlockQuadOutput, x: Float, y: Float, z: Float,
        region: BlockAndTintGetter, pos: BlockPos, state: BlockState, model: BlockStateModel, seed: Long,
        original: Operation<Void>, @Local(index = 12) layers: Map<ChunkSectionLayer, BufferBuilder>,
        @Share("terrainSources") capture: LocalRef<D3D12TerrainLayerSources.Capture?>) {
        capture.get()?.selectSource(D3D12TerrainSource.BLOCK_MODEL, layers)
        original.call(renderer, output, x, y, z, region, pos, state, model, seed)
    }

    @WrapOperation(method = [COMPILE], at = [At(value = "INVOKE", target =
        "Lnet/minecraft/client/renderer/block/FluidRenderer;tesselate(Lnet/minecraft/client/renderer/block/BlockAndTintGetter;" +
            "Lnet/minecraft/core/BlockPos;Lnet/minecraft/client/renderer/block/FluidRenderer\$Output;" +
            "Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/material/FluidState;)V")])
    private fun D3D12RecordFluid(renderer: FluidRenderer, region: BlockAndTintGetter, pos: BlockPos,
        output: FluidRenderer.Output, block: BlockState, fluid: FluidState, original: Operation<Void>,
        @Local(index = 12) layers: Map<ChunkSectionLayer, BufferBuilder>,
        @Share("terrainSources") capture: LocalRef<D3D12TerrainLayerSources.Capture?>) {
        capture.get()?.selectSource(D3D12TerrainSource.FLUID, layers)
        original.call(renderer, region, pos, output, block, fluid)
    }

    @WrapOperation(method = [COMPILE], at = [At(value = "INVOKE", target =
        "Lnet/neoforged/neoforge/client/fluid/CustomFluidRenderer;renderFluid(Lnet/minecraft/client/renderer/block/FluidRenderer;" +
            "Lnet/minecraft/world/level/material/FluidState;Lnet/minecraft/client/renderer/block/BlockAndTintGetter;" +
            "Lnet/minecraft/core/BlockPos;Lnet/minecraft/client/renderer/block/FluidRenderer\$Output;" +
            "Lnet/minecraft/world/level/block/state/BlockState;)Z")])
    private fun D3D12RecordCustomFluid(custom: CustomFluidRenderer, renderer: FluidRenderer, fluid: FluidState,
        region: BlockAndTintGetter, pos: BlockPos, output: FluidRenderer.Output, block: BlockState, original: Operation<Boolean>,
        @Local(index = 12) layers: Map<ChunkSectionLayer, BufferBuilder>,
        @Share("terrainSources") capture: LocalRef<D3D12TerrainLayerSources.Capture?>): Boolean {
        capture.get()?.selectSource(D3D12TerrainSource.FLUID, layers)
        return original.call(custom, renderer, fluid, region, pos, output, block)
    }

    @WrapOperation(method = [COMPILE], at = [At(value = "INVOKE", target =
        "Lnet/neoforged/neoforge/client/ClientHooks;addAdditionalGeometry(Ljava/util/List;Ljava/util/function/Function;" +
            "Lnet/minecraft/client/renderer/chunk/RenderSectionRegion;Lnet/minecraft/client/renderer/block/ModelBlockRenderer;)V")])
    private fun D3D12RecordAdditionalGeometry(renderers: List<AddSectionGeometryEvent.AdditionalSectionRenderer>,
        output: Function<ChunkSectionLayer, VertexConsumer>, region: RenderSectionRegion, renderer: ModelBlockRenderer,
        original: Operation<Void>, @Local(index = 12) layers: Map<ChunkSectionLayer, BufferBuilder>,
        @Share("terrainSources") capture: LocalRef<D3D12TerrainLayerSources.Capture?>) {
        capture.get()?.selectSource(D3D12TerrainSource.NEOFORGE_ADDITIONAL, layers)
        original.call(renderers, output, region, renderer)
    }

    @ModifyReturnValue(method = [COMPILE], at = [At("RETURN")])
    private fun D3D12PublishTerrainSources(result: SectionCompiler.Results,
        @Local(argsOnly = true) sectionPos: SectionPos,
        @Share("terrainSources") capture: LocalRef<D3D12TerrainLayerSources.Capture?>): SectionCompiler.Results {
        val sources = capture.get() ?: return result
        try {
            val ranges = sources.freeze { layer ->
                result.renderedLayers[layer]?.drawState()?.vertexCount() ?: 0
            }
            if (result.renderedLayers.isNotEmpty()) {
                D3D12CompiledGeometryResult::class.java.cast(result).compiledGeometry =
                    D3D12SectionGeometry(result.renderedLayers, layerSources = ranges, sectionNode = sectionPos.asLong())
            }
        } catch (failure: Throwable) {
            runCatching { result.release() }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
        return result
    }
}
