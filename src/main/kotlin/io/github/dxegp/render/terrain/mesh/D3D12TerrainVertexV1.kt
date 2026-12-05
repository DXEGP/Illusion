package io.github.dxegp.render.terrain.mesh

import com.mojang.blaze3d.vertex.DefaultVertexFormat
import com.mojang.blaze3d.vertex.MeshData
import com.mojang.renderpearl.api.GpuFormat
import com.mojang.renderpearl.api.pipeline.IndexType
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.BitSet

/** 借用 26.3 SectionCompiler 的 BLOCK 数据，只在 MeshData 关闭前读取。 */
internal class D3D12TerrainVertexV1 private constructor(
    val vertexCount: Int,
    private val vertices: ByteBuffer,
    private val indices: ByteBuffer?,
    private val indexType: IndexType,
) {
    data class AtlasShading(val rgba: Int, val u: Float, val v: Float, val lightU: Short, val lightV: Short)

    val quadCount: Int get() = vertexCount / VERTICES_PER_QUAD
    val indexCount: Int get() = quadCount * INDICES_PER_QUAD
    val vertexBytes: Int get() = vertices.remaining()
    val indexBytes: Int get() = indices?.remaining() ?: 0

    fun position(vertex: Int, axis: Int): Float = vertices.getFloat(vertex * STRIDE + axis * Float.SIZE_BYTES)

    fun atlasShading(vertex: Int): AtlasShading {
        val offset = vertex * STRIDE
        return AtlasShading(vertices.getInt(offset + COLOR_OFFSET),
            vertices.getFloat(offset + UV_OFFSET), vertices.getFloat(offset + UV_OFFSET + Float.SIZE_BYTES),
            vertices.getShort(offset + LIGHT_OFFSET), vertices.getShort(offset + LIGHT_OFFSET + Short.SIZE_BYTES))
    }

    fun sourceIndex(index: Int): Int {
        val buffer = indices ?: return index / INDICES_PER_QUAD * VERTICES_PER_QUAD + quadCorners[index % INDICES_PER_QUAD]
        val byteOffset = index * indexType.bytes
        return when (indexType) {
            IndexType.SHORT -> buffer.getShort(byteOffset).toUShort().toInt()
            IndexType.INT -> buffer.getInt(byteOffset)
        }
    }

    companion object {
        const val VERSION = 1
        const val STRIDE = 28
        const val VERTICES_PER_QUAD = 4
        const val INDICES_PER_QUAD = 6
        private const val COLOR_OFFSET = 12
        private const val UV_OFFSET = 16
        private const val LIGHT_OFFSET = 24
        private val quadCorners = intArrayOf(0, 1, 2, 2, 3, 0)

        fun borrow(mesh: MeshData): D3D12TerrainVertexV1 {
            val draw = mesh.drawState()
            val format = draw.format()
            require(format == DefaultVertexFormat.BLOCK && layoutMatches) { "BLOCK v$VERSION format: $format" }
            require(draw.primitiveTopology() == PrimitiveTopology.QUADS) { "Topology: ${draw.primitiveTopology()}" }
            val vertexCount = draw.vertexCount()
            val vertices = mesh.vertexBuffer().slice().order(ByteOrder.LITTLE_ENDIAN)
            val indices = mesh.indexBuffer()?.slice()?.order(ByteOrder.LITTLE_ENDIAN)
            val input = D3D12TerrainVertexV1(vertexCount, vertices, indices, draw.indexType())
            require(vertexCount > 0 && vertexCount % VERTICES_PER_QUAD == 0 &&
                input.vertexBytes.toLong() == vertexCount.toLong() * STRIDE && draw.indexCount() == input.indexCount) {
                "Vertex/index counts: $vertexCount/${draw.indexCount()} (${input.vertexBytes} B)"
            }
            if (indices != null) {
                require(input.indexBytes.toLong() == input.indexCount.toLong() * draw.indexType().bytes) {
                    "Index size: ${input.indexBytes} B (${input.indexCount} ${draw.indexType()})"
                }
                val seenQuads = BitSet(input.quadCount)
                for (firstIndex in 0 until input.indexCount step INDICES_PER_QUAD) {
                    val firstVertex = input.sourceIndex(firstIndex)
                    val quad = firstVertex / VERTICES_PER_QUAD
                    require(firstVertex in 0 until vertexCount && firstVertex % VERTICES_PER_QUAD == 0 &&
                        !seenQuads[quad]) { "Noncanonical quad at index $firstIndex ($firstVertex)" }
                    for (corner in 1 until INDICES_PER_QUAD) {
                        require(input.sourceIndex(firstIndex + corner) == firstVertex + quadCorners[corner]) {
                            "Noncanonical quad at index ${firstIndex + corner}"
                        }
                    }
                    seenQuads.set(quad)
                }
            }
            return input
        }

        private val layoutMatches = DefaultVertexFormat.BLOCK.let { format ->
            format.vertexSize == STRIDE && format.elements.map { Triple(it.name(), it.offset(), it.format()) } == listOf(
                Triple("Position", 0, GpuFormat.RGB32_FLOAT),
                Triple("Color", COLOR_OFFSET, GpuFormat.RGBA8_UNORM),
                Triple("UV0", UV_OFFSET, GpuFormat.RG32_FLOAT),
                Triple("UV2", LIGHT_OFFSET, GpuFormat.RG16_SINT),
            )
        }
    }
}
