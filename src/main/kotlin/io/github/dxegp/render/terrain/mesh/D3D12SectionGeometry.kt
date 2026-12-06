package io.github.dxegp.render.terrain.mesh

import com.mojang.blaze3d.vertex.MeshData
import io.github.dxegp.config.D3D12Settings
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import java.util.concurrent.atomic.AtomicLong
import java.nio.ByteBuffer

class D3D12SectionGeometry(renderedLayers: Map<ChunkSectionLayer, MeshData>, meshQuads: Int = D3D12Settings.meshQuads,
    layerSources: Map<ChunkSectionLayer, D3D12TerrainLayerSources>? = null, internal val sectionNode: Long? = null) {
    class LayerUpload(
        val generation: Long,
        val layer: String,
        val indexCount: Int,
        val vertexBytes: Int,
        val indexBytes: Int,
        meshlets: List<D3D12MeshletBuilder.Meshlet>,
        val sources: D3D12TerrainLayerSources? = null,
        internal var compactUpload: ByteBuffer? = null,
    ) {
        val meshlets: List<D3D12MeshletBuilder.Meshlet> = meshlets.toList()
        val quadCount: Int
            get() = indexCount / D3D12TerrainVertexV1.INDICES_PER_QUAD
        val maximumMeshletQuads = meshlets.maxOfOrNull { it.quadCount } ?: 0
        val bounded = meshlets.all { it.directionMask and D3D12MeshletBuilder.BOUNDS_OUTSIDE_SECTION == 0 }

        init {
            require(generation > 0L && layer.isNotEmpty() && indexCount > 0 &&
                indexCount % D3D12TerrainVertexV1.INDICES_PER_QUAD == 0)
            require(vertexBytes > 0 && indexBytes >= 0 && meshlets.isNotEmpty())
            require(sources == null || sources.vertexCount == quadCount * D3D12TerrainVertexV1.VERTICES_PER_QUAD)
            require(meshlets.zipWithNext().all { (first, second) -> first.firstQuad < second.firstQuad })
            require(meshlets.all { it.firstQuad >= 0 && it.quadCount > 0 &&
                it.firstQuad + it.quadCount <= quadCount })
            require(meshlets.sumOf { it.quadCount } == quadCount)
        }
    }

    private val generation = nextGeneration.incrementAndGet()
    @Volatile private var layers: Array<LayerUpload?>? = arrayOfNulls<LayerUpload>(ChunkSectionLayer.entries.size).also { table ->
        for ([layer, mesh] in renderedLayers) {
            try {
                val input = D3D12TerrainVertexV1.borrow(mesh)
                val sources = layerSources?.getValue(layer)
                val compact = D3D12CompactTerrainVertex.encode(mesh.vertexBuffer()) ?: continue
                val partition = if (layer == ChunkSectionLayer.SOLID && input.indexBytes == 0)
                    D3D12MeshletBuilder.Partition.DIRECTION_RUNS else D3D12MeshletBuilder.Partition.FIXED
                val meshlets = D3D12MeshletBuilder.build(compact, meshQuads, partition)
                table[layer.ordinal] = LayerUpload(generation, layer.name, input.indexCount,
                    compact.remaining(), input.indexBytes, meshlets, sources, compact)
            } catch (failure: IllegalArgumentException) {
                throw IllegalArgumentException("SectionCompiler ${layer.pipeline(false).location}: ${failure.message}", failure)
            }
        }
    }

    fun snapshot(layer: ChunkSectionLayer): LayerUpload? = layers?.get(layer.ordinal)

    fun snapshot(layer: String): LayerUpload? = ChunkSectionLayer.entries.firstOrNull { it.name == layer }?.let(::snapshot)

    fun retire() {
        layers = null
    }

    private companion object {
        val nextGeneration = AtomicLong()
    }
}
