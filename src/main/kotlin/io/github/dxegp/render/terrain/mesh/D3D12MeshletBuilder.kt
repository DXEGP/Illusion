package io.github.dxegp.render.terrain.mesh

import java.nio.ByteBuffer
import kotlin.math.ceil
import kotlin.math.floor

/**
 * meshlet 生成器（CPU 纯函数，不碰 GPU）：切分 + 量化 AABB + 方向掩码。
 * 从最终 20 B 顶点的 section 局部坐标和三角绕序生成 [Meshlet.directionMask]。
 * AABB 量化 `[0,16] -> [0,255]`（x15.9375）。
 */
object D3D12MeshletBuilder {

    const val VERTEX_STRIDE = D3D12CompactTerrainVertex.STRIDE

    /** 1 meshlet = 16 Quad = 64 顶点 / 32 三角形。 */
    const val QUADS_PER_MESHLET = 16

    /** 一个 Quad 的顶点数：BufferBuilder 固定 4 顶点一个面。 */
    const val VERTICES_PER_QUAD = D3D12TerrainVertexV1.VERTICES_PER_QUAD

    /** 每条 `MeshletDescriptor` 的字节数（见 [Meshlet.pack]）。 */
    const val MESHLET_DESC_BYTES = 16

    const val DIR_POS_X = 1 shl 0
    const val DIR_NEG_X = 1 shl 1
    const val DIR_POS_Y = 1 shl 2
    const val DIR_NEG_Y = 1 shl 3
    const val DIR_POS_Z = 1 shl 4
    const val DIR_NEG_Z = 1 shl 5

    /** bit 6：交叉面 / 双面材质（草、花、斜面）—— 不能做背面剔除。 */
    const val DIR_NON_AXIS = 1 shl 6

    const val BOUNDS_OUTSIDE_SECTION = 1 shl 7

    /** 量化系数：`[0,16] * 15.9375 = [0,255]`（16 -> 255 而非 256，正好装进 uint8）。 */
    private const val QUANTIZE = 15.9375f

    /** meshlet 元数据；打包布局为两个量化 AABB、localVertexOffset 和保留字段。 */
    data class Meshlet(
        /** 在 section 内的 quad 序号（不是索引号）。 */
        val firstQuad: Int,
        val quadCount: Int,
        val quantMinX: Int, val quantMinY: Int, val quantMinZ: Int,
        val quantMaxX: Int, val quantMaxY: Int, val quantMaxZ: Int,
        /** 该 meshlet 内出现过的方向位（多个 = 混合朝向）。 */
        val directionMask: Int,
    ) {
        val isPure: Boolean get() = Integer.bitCount(directionMask) == 1

        internal fun overlapsSurface(other: Meshlet): Boolean {
            if ((directionMask or other.directionMask) and BOUNDS_OUTSIDE_SECTION != 0) return true
            val x = minOf(quantMaxX, other.quantMaxX) - maxOf(quantMinX, other.quantMinX)
            val y = minOf(quantMaxY, other.quantMaxY) - maxOf(quantMinY, other.quantMinY)
            val z = minOf(quantMaxZ, other.quantMaxZ) - maxOf(quantMinZ, other.quantMinZ)
            return x >= 0 && y >= 0 && z >= 0 && ((x > 0 && y > 0) || (y > 0 && z > 0) || (z > 0 && x > 0))
        }

        fun packedAabbMin(): Int =
            (quantMinX and 0xFF) or ((quantMinY and 0xFF) shl 8) or
                ((quantMinZ and 0xFF) shl 16) or ((quadCount and 0xFF) shl 24)

        fun packedAabbMax(): Int =
            (quantMaxX and 0xFF) or ((quantMaxY and 0xFF) shl 8) or
                ((quantMaxZ and 0xFF) shl 16) or ((directionMask and 0xFF) shl 24)

        /** 写一条 16 B 静态 descriptor。 */
        fun pack(dst: ByteBuffer) {
            dst.putInt(packedAabbMin())
            dst.putInt(packedAabbMax())
            dst.putInt(firstQuad * VERTICES_PER_QUAD)
            dst.putInt(0)
        }
    }

    internal enum class Partition { FIXED, DIRECTION_RUNS }

    internal fun build(vertices: ByteBuffer, quadsPerMeshlet: Int, partition: Partition): List<Meshlet> {
        require(quadsPerMeshlet == 16 || quadsPerMeshlet == 32 || quadsPerMeshlet == 64)
        val quads = vertices.remaining() / (VERTEX_STRIDE * VERTICES_PER_QUAD)
        val meshlets = ArrayList<Meshlet>((quads + quadsPerMeshlet - 1) / quadsPerMeshlet)
        val positions = IntArray(quadsPerMeshlet * 12)
        val directions = IntArray(quadsPerMeshlet)
        for (first in 0 until quads step quadsPerMeshlet) {
            val count = minOf(quadsPerMeshlet, quads - first)
            for (q in 0 until count) {
                for (corner in 0..3) {
                    val address = ((first + q) * 4 + corner) * VERTEX_STRIDE
                    val high = vertices.getInt(address)
                    val low = vertices.getInt(address + 4)
                    for (axis in 0..2) {
                        val shift = axis * 10
                        positions[q * 12 + corner * 3 + axis] =
                            (((high ushr shift and 1023) shl 10) or (low ushr shift and 1023)) - 8 * 32768
                    }
                }
                directions[q] = quadDirection(positions, q * 12)
            }
            val firstDescriptor = meshlets.size
            var start = 0
            val minimumRun = quadsPerMeshlet / 4
            var cursor = 0
            while (partition == Partition.DIRECTION_RUNS && cursor < count) {
                val direction = directions[cursor]
                var end = cursor + 1
                while (end < count && directions[end] == direction) end++
                if (direction != DIR_NON_AXIS && end - cursor >= minimumRun) {
                    if (start < cursor) meshlets.add(descriptor(first, start, cursor, positions, directions))
                    meshlets.add(descriptor(first, cursor, end, positions, directions))
                    start = end
                }
                cursor = end
            }
            if (start < count) meshlets.add(descriptor(first, start, count, positions, directions))
            // DispatchGraph may schedule split descriptors in either order at equal depth.
            for (i in firstDescriptor until meshlets.size) {
                val a = meshlets[i]
                if ((firstDescriptor until i).any { j -> a.overlapsSurface(meshlets[j]) }) {
                    meshlets.subList(firstDescriptor, meshlets.size).clear()
                    meshlets.add(descriptor(first, 0, count, positions, directions))
                    break
                }
            }
        }
        return meshlets
    }

    private fun descriptor(first: Int, start: Int, end: Int, positions: IntArray, directions: IntArray): Meshlet {
        var mask = 0
        var minX = Int.MAX_VALUE
        var minY = Int.MAX_VALUE
        var minZ = Int.MAX_VALUE
        var maxX = Int.MIN_VALUE
        var maxY = Int.MIN_VALUE
        var maxZ = Int.MIN_VALUE
        for (quad in start until end) {
            mask = mask or directions[quad]
            for (corner in quad * 12 until (quad + 1) * 12 step 3) {
                minX = minOf(minX, positions[corner])
                maxX = maxOf(maxX, positions[corner])
                minY = minOf(minY, positions[corner + 1])
                maxY = maxOf(maxY, positions[corner + 1])
                minZ = minOf(minZ, positions[corner + 2])
                maxZ = maxOf(maxZ, positions[corner + 2])
            }
        }
        if (minOf(minX, minY, minZ) < 0 || maxOf(maxX, maxY, maxZ) > 16 * 32768) mask = mask or BOUNDS_OUTSIDE_SECTION
        return Meshlet(first + start, end - start,
            quantizeMin(minX / 32768f), quantizeMin(minY / 32768f), quantizeMin(minZ / 32768f),
            quantizeMax(maxX / 32768f), quantizeMax(maxY / 32768f), quantizeMax(maxZ / 32768f), mask)
    }

    private fun quadDirection(p: IntArray, base: Int): Int {
        for (axis in 0..2) {
            val n = base + axis
            if (p[n] != p[n + 3] || p[n] != p[n + 6] || p[n] != p[n + 9]) continue
            val u = base + (axis + 1) % 3
            val v = base + (axis + 2) % 3
            val diagonalU = (p[u + 6] - p[u]).toLong()
            val diagonalV = (p[v + 6] - p[v]).toLong()
            // The mesh shader emits (0,1,2) and (0,2,3). Both triangles must face the same way.
            val a = (p[u + 3] - p[u]) * diagonalV - (p[v + 3] - p[v]) * diagonalU
            val b = diagonalU * (p[v + 9] - p[v]) - diagonalV * (p[u + 9] - p[u])
            return when {
                a > 0 && b > 0 -> 1 shl (2 * axis)
                a < 0 && b < 0 -> 2 shl (2 * axis)
                else -> DIR_NON_AXIS
            }
        }
        return DIR_NON_AXIS
    }

    private fun quantizeMin(value: Float): Int = floor(value.toDouble() * QUANTIZE).toInt().coerceIn(0, 255)

    private fun quantizeMax(value: Float): Int = ceil(value.toDouble() * QUANTIZE).toInt().coerceIn(0, 255)

    /** 量化值的反解（GLSL 侧应写成 `q / 15.9375`，与这里互为逆运算）。 */
    fun dequantize(q: Int): Float = (q and 0xFF) / QUANTIZE
}
