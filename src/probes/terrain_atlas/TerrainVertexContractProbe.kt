package io.github.dxegp.render.terrain.mesh

import com.mojang.blaze3d.vertex.BufferBuilder
import com.mojang.blaze3d.vertex.ByteBufferBuilder
import com.mojang.blaze3d.vertex.VertexSorting
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import java.nio.ByteBuffer
import java.nio.ByteOrder

fun main() {
    val layer = ChunkSectionLayer.TRANSLUCENT
    ByteBufferBuilder(512).use { vertexBytes ->
        val producer = BufferBuilder(vertexBytes, PrimitiveTopology.QUADS, layer.vertexFormat())
        val corners = arrayOf(
            floatArrayOf(-0.25f, 0f, 0f), floatArrayOf(1f, 0f, 0f),
            floatArrayOf(1f, 1f, 0f), floatArrayOf(0f, 1f, 0.5f),
            floatArrayOf(1f, 0f, 0f), floatArrayOf(16.25f, 0f, 0f),
            floatArrayOf(1f, 1f, 0f), floatArrayOf(0f, 1f, 0f),
        )
        var written = 0
        val capture = D3D12TerrainLayerSources.Capture()
        val sourceByRange = listOf(D3D12TerrainSource.BLOCK_MODEL, D3D12TerrainSource.FLUID,
            D3D12TerrainSource.BLOCK_MODEL, D3D12TerrainSource.NEOFORGE_ADDITIONAL)
        for (source in sourceByRange) {
            capture.selectSource(source, mapOf(layer to producer)) { written }
            repeat(2) {
                val position = corners[written]
                producer.addVertex(position[0], position[1], position[2])
                    .setColor(17 + written, 34, 51, 68).setUv(if (written == 2) 1f else 0.125f, 0.75f).setUv2(0, 240)
                written++
            }
        }
        producer.buildOrThrow().use { mesh ->
            val sequential = D3D12TerrainVertexV1.borrow(mesh)
            val sourceLayers = capture.freeze { if (it == layer) mesh.drawState().vertexCount() else 0 }
            check(sourceLayers.keys == setOf(layer))
            check(sequential.position(0, 0) == -0.25f && sequential.position(5, 0) == 16.25f)
            check(sequential.atlasShading(0) == D3D12TerrainVertexV1.AtlasShading(0x44332211, 0.125f, 0.75f, 0, 240))
            val captured = checkNotNull(D3D12SectionGeometry(mapOf(layer to mesh), 16, sourceLayers).snapshot(layer.name))
            val packed = checkNotNull(captured.compactUpload)
            check(packed.remaining() == 160 && packed.getInt(8) == 0x44332211 && packed.getInt(16) == 0xf808)
            check((packed.getShort(12).toInt() and 0xffff) == 4097 && packed.getShort(52).toInt() == -1)
            for (vertex in corners.indices) {
                val high = packed.getInt(vertex * 20)
                val low = packed.getInt(vertex * 20 + 4)
                for (axis in 0..2) {
                    val shift = 10 * axis
                    val bits = (((high ushr shift) and 1023) shl 10) or ((low ushr shift) and 1023)
                    check(bits / 32768f - 8f == corners[vertex][axis])
                }
            }
            check(sequential.atlasShading(4).rgba == 0x44332215)
            check((0..5).map(sequential::sourceIndex) == listOf(0, 1, 2, 2, 3, 0))
            val meshlet = captured.meshlets.single()
            val expectedMask = D3D12MeshletBuilder.DIR_NON_AXIS or D3D12MeshletBuilder.DIR_POS_Z or
                D3D12MeshletBuilder.BOUNDS_OUTSIDE_SECTION
            check(meshlet.directionMask == expectedMask)
            check(!captured.bounded && captured.quadCount == 2)

            checkNotNull(mesh.sortQuads(vertexBytes, VertexSorting { intArrayOf(1, 0) }))
            val sorted = D3D12TerrainVertexV1.borrow(mesh)
            check((0..11).map(sorted::sourceIndex) == listOf(4, 5, 6, 6, 7, 4, 0, 1, 2, 2, 3, 0))
            val sortedCapture = checkNotNull(D3D12SectionGeometry(mapOf(layer to mesh), 16, sourceLayers).snapshot(layer.name))
            check(sortedCapture.indexBytes == 24 && sortedCapture.meshlets == captured.meshlets)
            val sources = checkNotNull(sortedCapture.sources)
            check(sources.ranges().toList() == sourceByRange.mapIndexed { index, source ->
                D3D12TerrainLayerSources.Range(source, index * 2, (index + 1) * 2)
            })
            check(sources.sourceAt(sorted.sourceIndex(2)) == D3D12TerrainSource.NEOFORGE_ADDITIONAL)
            check(sorted.atlasShading(sorted.sourceIndex(2)).rgba == 0x44332217)
            check(runCatching { capture.freeze { 0 } }.isFailure)
        }
    }

    ByteBufferBuilder(32).use { vertexBytes ->
        val producer = BufferBuilder(vertexBytes, PrimitiveTopology.QUADS, layer.vertexFormat())
        val capture = D3D12TerrainLayerSources.Capture()
        var count = 0
        for (source in listOf(D3D12TerrainSource.BLOCK_MODEL, D3D12TerrainSource.FLUID,
            D3D12TerrainSource.BLOCK_MODEL, D3D12TerrainSource.NEOFORGE_ADDITIONAL)) {
            capture.selectSource(source, mapOf(layer to producer)) { count }
            repeat(4) { corner -> producer.addVertex(corner.toFloat(), count.toFloat(), 0f)
                .setColor(count, 22, 33, 255).setUv(0.25f, 0.75f).setUv2(0, 240) }
            count += 4
        }
        producer.buildOrThrow().use { mesh ->
            mesh.vertexBuffer().put(12, 53)
            val sources = capture.freeze { if (it == layer) count else 0 }
            val geometry = checkNotNull(D3D12SectionGeometry(mapOf(layer to mesh), 16, sources).snapshot(layer.name))
            val packed = checkNotNull(geometry.compactUpload)
            check(packed.remaining() == count * 20 && packed.get(8) == 53.toByte())
            check(packed.get(4 * 20 + 8) == 4.toByte() && packed.get(12 * 20 + 8) == 12.toByte())
            val saved = packed.array().copyOf(packed.limit())
            geometry.finishUpload()
            geometry.finishUpload()
            check(geometry.compactUpload == null)
            val reused = checkNotNull(D3D12SectionGeometry(mapOf(layer to mesh), 32).snapshot(layer))
            val other = checkNotNull(D3D12SectionGeometry(mapOf(layer to mesh), 64).snapshot(layer))
            val copy = checkNotNull(reused.compactUpload)
            check(copy.remaining() == saved.size && saved.contentEquals(copy.array().copyOf(saved.size)))
            check(checkNotNull(other.compactUpload).array() !== copy.array())
            mesh.vertexBuffer().putFloat(16, 1.5f)
            check(D3D12SectionGeometry(mapOf(layer to mesh), 16, sources).snapshot(layer.name) == null)
        }
    }

    ByteBufferBuilder(256).use { vertexBytes ->
        val producer = BufferBuilder(vertexBytes, PrimitiveTopology.TRIANGLES, layer.vertexFormat())
        repeat(3) { producer.addVertex(it.toFloat(), 0f, 0f).setColor(255, 255, 255, 255).setUv(0f, 0f).setUv2(0, 0) }
        producer.buildOrThrow().use { mesh ->
            val error = runCatching { D3D12SectionGeometry(mapOf(layer to mesh), 16) }.exceptionOrNull()
            check(error is IllegalArgumentException && error.message.orEmpty().contains("Topology: TRIANGLES"))
        }
    }
    val capture = D3D12TerrainLayerSources.Capture()
    val solid = ChunkSectionLayer.SOLID
    val counts = mutableMapOf(solid to 4, layer to 0)
    val block = D3D12TerrainSource.BLOCK_MODEL
    val fluid = D3D12TerrainSource.FLUID
    val extra = D3D12TerrainSource.NEOFORGE_ADDITIONAL
    repeat(4096) { capture.selectSource(block, counts) { error("Unchanged source read a layer") } }
    capture.selectSource(fluid, counts) { it }
    counts[solid] = 8
    counts[layer] = 4
    capture.selectSource(fluid, counts) { error("Fluid fallback read a layer") }
    counts[layer] = 8
    capture.selectSource(block, counts) { it }
    counts[layer] = 12
    capture.selectSource(extra, counts) { it }
    counts[solid] = 12
    counts[layer] = 16
    val layers = capture.freeze { counts[it] ?: 0 }
    check(layers.getValue(solid).ranges().map { it.source }.toList() == listOf(block, fluid, extra))
    check(layers.getValue(layer).ranges().toList() == listOf(
        D3D12TerrainLayerSources.Range(fluid, 0, 8), D3D12TerrainLayerSources.Range(block, 8, 12),
        D3D12TerrainLayerSources.Range(extra, 12, 16)))
    // Cyclic (Y,Z), (Z,X), (X,Y) planes and opposite windings from real BLOCK geometry.
    fun directionalGeometry(layer: ChunkSectionLayer, coincident: Boolean): D3D12SectionGeometry.LayerUpload {
        ByteBufferBuilder(4096).use { bytes ->
            val output = BufferBuilder(bytes, PrimitiveTopology.QUADS, layer.vertexFormat())
            for (face in 0 until 6) {
                repeat(4) {
                    val axis = face / 2
                    val corners = if (face % 2 == 0) listOf(0, 1, 2, 3) else listOf(0, 3, 2, 1)
                    for (corner in corners) {
                        val xyz = FloatArray(3) { if (coincident) 0f else face * 2f }
                        if (corner == 1 || corner == 2) xyz[(axis + 1) % 3]++
                        if (corner >= 2) xyz[(axis + 2) % 3]++
                        output.addVertex(xyz[0], xyz[1], xyz[2]).setColor(face, 0, 0, 255)
                            .setUv(0.25f, 0.5f).setUv2(0, 240)
                    }
                }
            }
            output.buildOrThrow().use { mesh ->
                return checkNotNull(D3D12SectionGeometry(mapOf(layer to mesh), 16).snapshot(layer))
            }
        }
    }
    val directional = directionalGeometry(solid, false)
    check(directional.meshlets.map { it.directionMask } == List(6) { 1 shl it })
    check(directional.meshlets.map { it.firstQuad } == List(6) { it * 4 })
    val packedDirections = checkNotNull(directional.compactUpload)
    for (q in 0 until 24) check(packedDirections.get(q * 4 * 20 + 8).toInt() == q / 4)
    check(directionalGeometry(layer, false).meshlets.map { it.quadCount } == listOf(16, 8))
    check(directionalGeometry(solid, true).meshlets.map { it.quadCount } == listOf(16, 8))
    // Rebuilding overlapping faces on the same worker must not rewrite the previous six runs.
    val atlas = ByteBuffer.allocate(6 * D3D12MeshletBuilder.MESHLET_DESC_BYTES).order(ByteOrder.LITTLE_ENDIAN)
    directional.descriptors.writeTo(atlas)
    check(!atlas.hasRemaining() && directional.maximumMeshletQuads == 4 && directional.quadCount == 24)
    check(atlas.getInt(0) == 0x04000000 && atlas.getInt(4) == 0x01101000)
    check(atlas.getInt(80) == 0x049f9f9f && atlas.getInt(84) == 0x20a0b0b0)
    check(atlas.getInt(88) == 80 && atlas.getInt(92) == 0)
    println("Terrain vertex contract passed")
}
