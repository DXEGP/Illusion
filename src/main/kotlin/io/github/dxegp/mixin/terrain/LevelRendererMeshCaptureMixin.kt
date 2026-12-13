package io.github.dxegp.mixin.terrain

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod
import com.llamalad7.mixinextras.injector.ModifyExpressionValue
import com.llamalad7.mixinextras.injector.wrapoperation.Operation
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation
import com.llamalad7.mixinextras.sugar.Local
import com.mojang.renderpearl.api.buffers.GpuBufferSlice
import io.github.dxegp.config.D3D12Settings
import io.github.dxegp.d3d12.device.D3D12AdapterInfo
import io.github.dxegp.d3d12.device.isD3D12BackendActive
import io.github.dxegp.render.terrain.mesh.D3D12MeshDrawCapture
import io.github.dxegp.render.terrain.mesh.D3D12SectionGeometryOwner
import io.github.dxegp.render.terrain.mesh.TerrainGeometryExtractionSource
import it.unimi.dsi.fastutil.objects.ObjectArrayList
import net.minecraft.client.renderer.DynamicGpuData
import net.minecraft.client.renderer.LevelRenderer
import net.minecraft.client.renderer.ViewArea
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender
import net.minecraft.client.renderer.chunk.SectionMesh
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher
import net.minecraft.client.renderer.state.level.LevelRenderState
import net.minecraft.core.BlockPos
import org.joml.Matrix4fc
import org.objectweb.asm.Opcodes
import org.spongepowered.asm.mixin.Final
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.Shadow
import org.spongepowered.asm.mixin.Unique
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo
import java.util.IdentityHashMap

@Mixin(LevelRenderer::class)
abstract class LevelRendererMeshCaptureMixin {
    @Shadow @Final private lateinit var levelRenderState: LevelRenderState
    @Shadow private var sectionRenderDispatcher: SectionRenderDispatcher? = null
    @Unique private var d3d12Extraction: D3D12MeshDrawCapture.Extraction? = null
    @Unique private var d3d12PreviousBatches: Map<ChunkSectionLayer, List<D3D12MeshDrawCapture.Batch>> = emptyMap()
    @Unique private var d3d12ResidentExtraction: D3D12MeshDrawCapture.ResidentExtraction? = null
    @Unique private var d3d12ResidentFallback: IdentityHashMap<SectionMesh, Int>? = null

    @WrapMethod(method = ["prepareChunkRenders", "prepareChunkRendersIndirect"])
    private fun D3D12ExtractTerrain(modelView: Matrix4fc, respectTranslucentOrder: Boolean,
        original: Operation<ChunkSectionsToRender>): ChunkSectionsToRender {
        if (!isD3D12BackendActive()) return original.call(modelView, respectTranslucentOrder)

        D3D12MeshDrawCapture.beginExtraction()
        val extraction = D3D12MeshDrawCapture.Extraction(d3d12PreviousBatches)
        d3d12Extraction = extraction
        val resident = if (D3D12Settings.meshTerrain && !levelRenderState.renderWireframeTerrain &&
            (D3D12AdapterInfo.current?.resourceBindingTier ?: 0) >= 3) D3D12MeshDrawCapture.ResidentExtraction() else null
        d3d12ResidentExtraction = resident
        try {
            val result = original.call(modelView, respectTranslucentOrder)
            d3d12PreviousBatches = extraction.batches()
            (result as D3D12MeshDrawCapture.FrameTerrain).terrainBatches = resident?.batches() ?: d3d12PreviousBatches
            return result
        } catch (failure: Throwable) {
            d3d12PreviousBatches = emptyMap()
            D3D12MeshDrawCapture.clearExtractionReads()
            throw failure
        } finally {
            D3D12MeshDrawCapture.finishExtraction()
            d3d12Extraction = null
            d3d12ResidentExtraction = null
            d3d12ResidentFallback = null
        }
    }

    @ModifyExpressionValue(method = ["extractSectionDrawGroups"], at = [At(value = "FIELD", opcode = Opcodes.GETFIELD,
        target = "Lnet/minecraft/client/renderer/LevelRenderer;visibleSections:Lit/unimi/dsi/fastutil/objects/ObjectArrayList;")],
        require = 1, allow = 1)
    private fun D3D12TerrainVisibility(sections: ObjectArrayList<SectionRenderDispatcher.RenderSection>,
        @Local(index = 6) fadeDuration: Long, @Local(index = 8) now: Long,
        @Local(argsOnly = true) respectTranslucentOrder: Boolean): ObjectArrayList<SectionRenderDispatcher.RenderSection> {
        val extraction = d3d12ResidentExtraction ?: return sections
        val dispatcher = checkNotNull(sectionRenderDispatcher) as TerrainGeometryExtractionSource
        val allocations = checkNotNull(dispatcher.terrainGeometryDispatcher)
        val fallback = ObjectArrayList<SectionRenderDispatcher.RenderSection>()
        val captured = IdentityHashMap<SectionMesh, Int>()
        for (section in sections) {
            val mesh = section.getSectionMesh()
            val node = section.getSectionNode()
            val fade = section.getVisibility(now, fadeDuration)
            var hasIndexed = false
            var mask = 0
            for (layer in ChunkSectionLayer.entries) {
                val draw = mesh.getSectionDraw(layer) ?: continue
                if (layer.translucent() && respectTranslucentOrder ||
                    !allocations.captureResident(mesh, layer, draw, node, fade, extraction)) {
                    hasIndexed = true
                } else {
                    mask = mask or (1 shl layer.ordinal)
                }
            }
            if (hasIndexed) {
                fallback.add(section)
                if (mask != 0) captured[mesh] = mask
            }
        }
        d3d12ResidentFallback = captured
        return fallback
    }

    @WrapOperation(method = ["extractSectionDrawGroups"], at = [At(value = "INVOKE",
        target = "Lnet/minecraft/client/renderer/chunk/SectionRenderDispatcher;getRenderSectionSlice(Lnet/minecraft/client/renderer/chunk/SectionMesh;Lnet/minecraft/client/renderer/chunk/ChunkSectionLayer;)Lnet/minecraft/client/renderer/chunk/SectionRenderDispatcher\$RenderSectionBufferSlice;")])
    private fun D3D12SelectTerrain(dispatcher: SectionRenderDispatcher, mesh: SectionMesh, layer: ChunkSectionLayer,
        original: Operation<SectionRenderDispatcher.RenderSectionBufferSlice?>,
        @Local draw: SectionMesh.SectionDraw?,
        @Local section: SectionRenderDispatcher.RenderSection,
        @Local renderOrigin: BlockPos,
        @Local(index = 6) fadeDuration: Long,
        @Local(index = 8) now: Long,
        @Local(argsOnly = true) respectTranslucentOrder: Boolean): SectionRenderDispatcher.RenderSectionBufferSlice? {
        val extraction = d3d12Extraction
        if (extraction == null) return original.call(dispatcher, mesh, layer)
        if (draw == null) return null
        val allocations = checkNotNull((dispatcher as TerrainGeometryExtractionSource).terrainGeometryDispatcher)
        val resident = d3d12ResidentFallback
        if (resident != null && (resident[mesh] ?: 0) and (1 shl layer.ordinal) != 0) return null
        val meshStage = resident == null && !levelRenderState.renderWireframeTerrain &&
            !(layer.translucent() && respectTranslucentOrder)
        val geometry = if (D3D12Settings.meshTerrain && meshStage)
            (mesh as? D3D12SectionGeometryOwner)?.d3d12Geometry?.snapshot(layer) else null
        if (geometry != null && geometry.indexCount == draw.indexCount()) {
            val vertex = allocations.compactAllocation(mesh, layer, draw)
            if (vertex != null) {
                extraction.add(layer, renderOrigin.x, renderOrigin.y, renderOrigin.z,
                    section.getVisibility(now, fadeDuration), geometry, vertex)
                return null
            }
        }

        val slice = original.call(dispatcher, mesh, layer) ?: return null
        if (draw.hasCustomIndexBuffer() && slice.indexBuffer() == null) return slice
        val customIndexBytes = if (draw.hasCustomIndexBuffer())
            Math.multiplyExact(draw.indexCount().toLong(), draw.indexType().bytes.toLong()) else 0L
        allocations.captureReads(mesh, layer, slice, customIndexBytes)?.let(D3D12MeshDrawCapture::retainExtractionReads)
        return slice
    }

    @WrapOperation(method = ["prepareChunkRendersIndirect"], at = [At(value = "INVOKE",
        target = "Lnet/minecraft/client/renderer/DynamicGpuData;writeChunkSectionCommands(Ljava/util/List;)[Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;")])
    private fun D3D12WriteRemainingCommands(data: DynamicGpuData, groups: List<List<DynamicGpuData.IndexedDraw>>,
        original: Operation<Array<GpuBufferSlice>>): Array<GpuBufferSlice> =
        if (d3d12Extraction != null && groups.isEmpty()) emptyArray() else original.call(data, groups)

    @Inject(method = ["resetLevelRenderData"], at = [At("HEAD")])
    private fun D3D12ClearMeshCapture(callback: CallbackInfo) {
        d3d12PreviousBatches = emptyMap()
        if (isD3D12BackendActive()) D3D12MeshDrawCapture.clearExtractionReads()
    }

    @WrapOperation(method = ["invalidateCompiledGeometry", "resetLevelRenderData"],
        at = [At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/ViewArea;releaseAllBuffers()V")])
    private fun D3D12ResetTerrainGeneration(viewArea: ViewArea, original: Operation<Void?>) {
        val source = sectionRenderDispatcher as? TerrainGeometryExtractionSource
        if (source?.terrainGeometryDispatcher == null) {
            original.call(viewArea)
            return
        }
        d3d12PreviousBatches = emptyMap()
        source.releaseTerrainView { original.call(viewArea) }
    }
}
