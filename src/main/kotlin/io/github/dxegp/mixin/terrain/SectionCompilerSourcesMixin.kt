package io.github.dxegp.mixin.terrain

import com.llamalad7.mixinextras.injector.ModifyReturnValue
import com.llamalad7.mixinextras.injector.wrapoperation.Operation
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation
import com.llamalad7.mixinextras.sugar.Local
import com.llamalad7.mixinextras.sugar.Share
import com.llamalad7.mixinextras.sugar.ref.LocalRef
import com.mojang.blaze3d.vertex.BufferBuilder
import com.mojang.blaze3d.vertex.ByteBufferBuilder
import com.mojang.blaze3d.vertex.MeshData
import com.mojang.blaze3d.vertex.VertexSorting
import io.github.dxegp.d3d12.device.isD3D12BackendActive
import io.github.dxegp.render.terrain.mesh.D3D12CompiledGeometryResult
import io.github.dxegp.render.terrain.mesh.D3D12ModelParts
import io.github.dxegp.render.terrain.mesh.D3D12SectionCopy
import io.github.dxegp.render.terrain.mesh.D3D12SectionGeometry
import io.github.dxegp.render.terrain.mesh.D3D12SectionTraversal
import io.github.dxegp.render.terrain.mesh.D3D12SectionVisibility
import io.github.dxegp.render.terrain.mesh.D3D12TerrainLayerSources
import io.github.dxegp.render.terrain.mesh.D3D12TerrainSource
import io.github.dxegp.render.terrain.mesh.captureModelOutput
import io.github.dxegp.render.terrain.mesh.selectSource
import net.minecraft.client.renderer.block.BlockQuadOutput
import net.minecraft.client.renderer.block.BlockStateModelSet
import net.minecraft.client.renderer.block.ModelBlockRenderer
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import net.minecraft.client.renderer.chunk.RenderSectionRegion
import net.minecraft.client.renderer.chunk.SectionCompiler
import net.minecraft.client.renderer.chunk.VisGraph
import net.minecraft.client.renderer.chunk.VisibilitySet
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import net.minecraft.world.level.chunk.PalettedContainer
import org.spongepowered.asm.mixin.Final
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.Shadow
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.ModifyVariable
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable

private const val COMPILE = "compile(Lnet/minecraft/core/SectionPos;Lnet/minecraft/client/renderer/chunk/RenderSectionRegion;" +
    "Lcom/mojang/blaze3d/vertex/VertexSorting;Lnet/minecraft/client/renderer/SectionBufferBuilderPack;" +
    "Ljava/util/List;)Lnet/minecraft/client/renderer/chunk/SectionCompiler\$Results;"

@Mixin(SectionCompiler::class)
abstract class SectionCompilerSourcesMixin {
    @Shadow @Final private lateinit var blockModelSet: BlockStateModelSet

    @WrapOperation(method = [COMPILE], at = [At(value = "INVOKE", target =
        "Lnet/minecraft/core/BlockPos;betweenClosed(Lnet/minecraft/core/BlockPos;Lnet/minecraft/core/BlockPos;)Ljava/lang/Iterable;")],
        require = 1, allow = 1)
    private fun D3D12SectionBlocks(first: BlockPos, last: BlockPos, original: Operation<Iterable<BlockPos>>,
        @Local(argsOnly = true) region: RenderSectionRegion, @Local renderer: ModelBlockRenderer,
        @Local graph: VisGraph,
        @Share("terrainSources") capture: LocalRef<D3D12TerrainLayerSources.Capture?>): Iterable<BlockPos> {
        val sources = capture.get() ?: return original.call(first, last)
        if (renderer.javaClass !== ModelBlockRenderer::class.java || graph.javaClass !== VisGraph::class.java ||
            (renderer as D3D12ModelParts.Owner).terrainModelParts == null ||
            region.javaClass !== RenderSectionRegion::class.java || blockModelSet.javaClass !== BlockStateModelSet::class.java ||
            last.x - first.x != 15 || last.y - first.y != 15 || last.z - first.z != 15) return original.call(first, last)
        if ((first.x or first.y or first.z) and 15 != 0) return original.call(first, last)
        val copy = (region as RenderSectionRegionAccessor).D3D12Section(first.x shr 4, first.y shr 4, first.z shr 4)
        if (copy !is D3D12SectionCopy) return original.call(first, last)
        val source = SectionCopyAccessor::class.java.cast(copy)
        if (source.D3D12DebugLevel()) return original.call(first, last)
        val blocks = source.D3D12Blocks()
        if (blocks == null || blocks.javaClass !== PalettedContainer::class.java) return original.call(first, last)
        sources.traversedSectionRows = true
        return D3D12SectionTraversal(first, region, blockModelSet, copy, blocks, graph as VisGraphAccessor)
    }

    @WrapOperation(method = [COMPILE], at = [At(value = "INVOKE", target =
        "Lnet/minecraft/client/renderer/chunk/VisGraph;resolve()Lnet/minecraft/client/renderer/chunk/VisibilitySet;")],
        require = 1, allow = 1)
    private fun D3D12ResolveSection(graph: VisGraph, original: Operation<VisibilitySet>,
        @Share("terrainSources") capture: LocalRef<D3D12TerrainLayerSources.Capture?>): VisibilitySet {
        val sources = capture.get() ?: return original.call(graph)
        if (!sources.traversedSectionRows) return original.call(graph)
        val bits = graph as VisGraphAccessor
        val opaque = bits.D3D12OpaqueBlocks()
        val empty = bits.D3D12EmptyCount()
        if (opaque.length() > 4096 || empty !in 0..4096) return original.call(graph)
        return D3D12SectionVisibility.workers.get().resolve(opaque, empty)
    }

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
        "Lcom/mojang/blaze3d/vertex/MeshData;sortQuads(Lcom/mojang/blaze3d/vertex/ByteBufferBuilder;" +
            "Lcom/mojang/blaze3d/vertex/VertexSorting;)Lcom/mojang/blaze3d/vertex/MeshData\$SortState;")],
        require = 1, allow = 1)
    private fun D3D12SortSectionTransparency(mesh: MeshData, target: ByteBufferBuilder, sorting: VertexSorting,
        original: Operation<MeshData.SortState?>,
        @Share("terrainSources") capture: LocalRef<D3D12TerrainLayerSources.Capture?>): MeshData.SortState? =
        if (capture.get() == null) original.call(mesh, target, sorting) else null

    @Inject(method = [COMPILE], at = [At(value = "INVOKE", target =
        "Lnet/minecraft/client/renderer/block/ModelBlockRenderer;tesselateBlock(Lnet/minecraft/client/renderer/block/BlockQuadOutput;" +
            "FFFLnet/minecraft/client/renderer/block/BlockAndTintGetter;Lnet/minecraft/core/BlockPos;" +
            "Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/client/renderer/block/dispatch/BlockStateModel;J)V")],
        require = 1, allow = 1)
    private fun D3D12RecordBlockModel(callback: CallbackInfoReturnable<SectionCompiler.Results>?,
        @Local(index = 12) layers: Map<ChunkSectionLayer, BufferBuilder>,
        @Share("terrainSources") capture: LocalRef<D3D12TerrainLayerSources.Capture?>) {
        capture.get()?.selectSource(D3D12TerrainSource.BLOCK_MODEL, layers)
    }

    @Inject(method = [COMPILE], at = [
        At(value = "INVOKE", target =
            "Lnet/neoforged/neoforge/client/fluid/CustomFluidRenderer;renderFluid(Lnet/minecraft/client/renderer/block/FluidRenderer;" +
                "Lnet/minecraft/world/level/material/FluidState;Lnet/minecraft/client/renderer/block/BlockAndTintGetter;" +
                "Lnet/minecraft/core/BlockPos;Lnet/minecraft/client/renderer/block/FluidRenderer\$Output;" +
                "Lnet/minecraft/world/level/block/state/BlockState;)Z"),
        At(value = "INVOKE", target =
            "Lnet/minecraft/client/renderer/block/FluidRenderer;tesselate(Lnet/minecraft/client/renderer/block/BlockAndTintGetter;" +
                "Lnet/minecraft/core/BlockPos;Lnet/minecraft/client/renderer/block/FluidRenderer\$Output;" +
                "Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/material/FluidState;)V"),
    ], require = 2, allow = 2)
    private fun D3D12RecordFluid(callback: CallbackInfoReturnable<SectionCompiler.Results>?,
        @Local(index = 12) layers: Map<ChunkSectionLayer, BufferBuilder>,
        @Share("terrainSources") capture: LocalRef<D3D12TerrainLayerSources.Capture?>) {
        capture.get()?.selectSource(D3D12TerrainSource.FLUID, layers)
    }

    @Inject(method = [COMPILE], at = [At(value = "INVOKE", target =
        "Lnet/neoforged/neoforge/client/ClientHooks;addAdditionalGeometry(Ljava/util/List;Ljava/util/function/Function;" +
            "Lnet/minecraft/client/renderer/chunk/RenderSectionRegion;Lnet/minecraft/client/renderer/block/ModelBlockRenderer;)V")],
        require = 1, allow = 1)
    private fun D3D12RecordAdditionalGeometry(callback: CallbackInfoReturnable<SectionCompiler.Results>?,
        @Local(index = 12) layers: Map<ChunkSectionLayer, BufferBuilder>,
        @Share("terrainSources") capture: LocalRef<D3D12TerrainLayerSources.Capture?>) {
        capture.get()?.selectSource(D3D12TerrainSource.NEOFORGE_ADDITIONAL, layers)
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
