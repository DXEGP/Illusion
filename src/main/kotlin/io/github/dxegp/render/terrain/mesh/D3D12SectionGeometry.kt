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
    ) {
        internal var compactUpload: ByteBuffer? = null
            private set

        internal constructor(generation: Long, layer: String, input: D3D12TerrainVertexV1,
            encoded: D3D12MeshletBuilder.Encoded, sources: D3D12TerrainLayerSources?) : this(generation, layer,
            input.indexCount, encoded.vertices.remaining(), input.indexBytes, encoded.meshlets, sources) {
            compactUpload = encoded.vertices
        }

        internal fun finishUpload() {
            val vertices = compactUpload ?: return
            compactUpload = null
            D3D12CompactTerrainVertex.recycle(vertices)
        }

        internal val descriptors = meshlets as? D3D12MeshletBuilder.Descriptors ?: D3D12MeshletBuilder.Descriptors(meshlets)
        val meshlets: List<D3D12MeshletBuilder.Meshlet> get() = descriptors
        @Volatile internal var descriptorLocation: D3D12MeshletResidency.DescriptorLocation? = null
        val quadCount: Int get() = descriptors.quadCount
        val maximumMeshletQuads: Int get() = descriptors.maximumQuads
        val bounded: Boolean get() = descriptors.bounded

        init {
            require(generation > 0L && layer.isNotEmpty() && indexCount > 0 &&
                indexCount % D3D12TerrainVertexV1.INDICES_PER_QUAD == 0)
            require(vertexBytes > 0 && indexBytes >= 0 && descriptors.isNotEmpty())
            require(quadCount == indexCount / D3D12TerrainVertexV1.INDICES_PER_QUAD)
            require(sources == null || sources.vertexCount == quadCount * D3D12TerrainVertexV1.VERTICES_PER_QUAD)
        }
    }

    private val generation = nextGeneration.incrementAndGet()
    @Volatile private var layers: Array<LayerUpload?>? = arrayOfNulls<LayerUpload>(ChunkSectionLayer.entries.size).also { table ->
        for ([layer, mesh] in renderedLayers) {
            try {
                val input = D3D12TerrainVertexV1.borrow(mesh)
                val sources = layerSources?.getValue(layer)
                val partition = if (layer == ChunkSectionLayer.SOLID && input.indexBytes == 0)
                    D3D12MeshletBuilder.Partition.DIRECTION_RUNS else D3D12MeshletBuilder.Partition.FIXED
                val encoded = D3D12MeshletBuilder.build(mesh.vertexBuffer(), meshQuads, partition) ?: continue
                table[layer.ordinal] = LayerUpload(generation, layer.name, input, encoded, sources)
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
