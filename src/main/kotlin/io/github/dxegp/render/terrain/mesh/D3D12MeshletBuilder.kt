package io.github.dxegp.render.terrain.mesh

import it.unimi.dsi.fastutil.longs.LongArrayList
import org.lwjgl.system.MemoryUtil
import java.lang.invoke.MethodHandles
import java.nio.ByteBuffer
import java.nio.ByteOrder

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

    private fun packedWord(x: Int, y: Int, z: Int, extra: Int): Int =
        (x and 255) or ((y and 255) shl 8) or ((z and 255) shl 16) or (extra shl 24)

    private fun packedBounds(lo: Int, hi: Int): Long = (lo.toLong() and 0xffffffffL) or (hi.toLong() shl 32)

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
        val isPure: Boolean get() = directionMask.countOneBits() == 1

        fun packedAabbMin(): Int = packedWord(quantMinX, quantMinY, quantMinZ, quadCount)

        fun packedAabbMax(): Int = packedWord(quantMaxX, quantMaxY, quantMaxZ, directionMask)

        /** 写一条 16 B 静态 descriptor。 */
        fun pack(dst: ByteBuffer) {
            dst.putInt(packedAabbMin())
            dst.putInt(packedAabbMax())
            dst.putInt(firstQuad * VERTICES_PER_QUAD)
            dst.putInt(0)
        }
    }

    private val descriptorWords = MethodHandles.byteArrayViewVarHandle(LongArray::class.java, ByteOrder.LITTLE_ENDIAN)

    /** Immutable little-endian atlas bytes. Only callers inspecting an individual meshlet need its object form. */
    internal class Descriptors(bounds: LongArrayList) : AbstractList<Meshlet>(), RandomAccess {
        constructor(source: List<Meshlet>) : this(LongArrayList(source.size).apply {
            var first = 0
            for (meshlet in source) {
                require(meshlet.firstQuad == first && meshlet.quadCount in 1..64)
                first = Math.addExact(first, meshlet.quadCount)
                add(packedBounds(meshlet.packedAabbMin(), meshlet.packedAabbMax()))
            }
        })

        override val size = bounds.size
        private val packed = ByteArray(Math.multiplyExact(size, MESHLET_DESC_BYTES))
        val maximumQuads: Int
        val quadCount: Int
        val bounded: Boolean

        init {
            var nextQuad = 0
            var largest = 0
            var directions = 0
            for (index in 0 until size) {
                val words = bounds.getLong(index)
                val count = words.toInt() ushr 24
                require(count in 1..64 && nextQuad <= Int.MAX_VALUE / VERTICES_PER_QUAD - count)
                val offset = index * MESHLET_DESC_BYTES
                descriptorWords.set(packed, offset, words)
                descriptorWords.set(packed, offset + Long.SIZE_BYTES, (nextQuad * VERTICES_PER_QUAD).toLong())
                nextQuad += count
                largest = maxOf(largest, count)
                directions = directions or (words ushr 56).toInt()
            }
            maximumQuads = largest
            quadCount = nextQuad
            bounded = directions and BOUNDS_OUTSIDE_SECTION == 0
        }

        override fun get(index: Int): Meshlet {
            if (index !in indices) throw IndexOutOfBoundsException("Meshlet $index of $size")
            val offset = index * MESHLET_DESC_BYTES
            val words = descriptorWords.get(packed, offset) as Long
            val lo = words.toInt()
            val hi = (words ushr 32).toInt()
            val vertex = descriptorWords.get(packed, offset + Long.SIZE_BYTES) as Long
            return Meshlet(vertex.toInt() / VERTICES_PER_QUAD, lo ushr 24,
                lo and 255, (lo ushr 8) and 255, (lo ushr 16) and 255,
                hi and 255, (hi ushr 8) and 255, (hi ushr 16) and 255, hi ushr 24)
        }

        fun writeTo(destination: ByteBuffer) {
            destination.put(packed)
        }
    }

    private const val MAX_CACHED_QUADS = 16 * 1024

    private class Workspace {
        val positions = IntArray(64 * 12)
        val directions = IntArray(64)
        val bounds = LongArrayList(64)
        private val runEnds = IntArray(64)

        fun splitDirectionRuns(count: Int, minimumRun: Int): Int {
            var runs = 0
            var start = 0
            var cursor = 0
            while (cursor < count) {
                val direction = directions[cursor]
                var end = cursor + 1
                while (end < count && directions[end] == direction) end++
                if (direction != DIR_NON_AXIS && end - cursor >= minimumRun) {
                    if (start < cursor) runEnds[runs++] = cursor
                    runEnds[runs++] = end
                    start = end
                }
                cursor = end
            }
            if (start < count) runEnds[runs++] = count
            return runs
        }

        fun appendMeshlets(output: LongArrayList, count: Int, runs: Int) {
            val first = output.size
            var start = 0
            for (run in 0 until runs) {
                val end = if (runs == 1) count else runEnds[run]
                val current = descriptor(start, end, positions, directions)
                // DispatchGraph may schedule split descriptors in either order at equal depth.
                for (previous in first until output.size) {
                    if (!overlapsSurface(current, output.getLong(previous))) continue
                    output.size(first)
                    output.add(descriptor(0, count, positions, directions))
                    return
                }
                output.add(current)
                start = end
            }
        }
    }

    private val workspaces = ThreadLocal.withInitial(::Workspace)

    internal enum class Partition { FIXED, DIRECTION_RUNS }

    internal class Encoded(val vertices: ByteBuffer, val meshlets: Descriptors)

    internal fun build(vertices: ByteBuffer, quadsPerMeshlet: Int, partition: Partition): Encoded? {
        require(quadsPerMeshlet == 16 || quadsPerMeshlet == 32 || quadsPerMeshlet == 64)
        val quadBytes = VERTICES_PER_QUAD * D3D12TerrainVertexV1.STRIDE
        require(vertices.isDirect && vertices.hasRemaining() && vertices.remaining() % quadBytes == 0)
        val quads = vertices.remaining() / quadBytes
        val packed = D3D12CompactTerrainVertex.acquire(quads * VERTICES_PER_QUAD)
        val scratch = workspaces.get()
        val bounds = if (quads <= MAX_CACHED_QUADS) {
            scratch.bounds.also { it.clear() }
        } else LongArrayList((quads + quadsPerMeshlet - 1) / quadsPerMeshlet)
        val positions = scratch.positions
        val directions = scratch.directions
        val startAddress = MemoryUtil.memAddress(vertices)
        val output = packed.array()
        val packedQuadBytes = VERTICES_PER_QUAD * VERTEX_STRIDE
        check(packed.arrayOffset() == 0 && packed.position() == 0 && packed.limit() == quads * packedQuadBytes)
        for (first in 0 until quads step quadsPerMeshlet) {
            val count = minOf(quadsPerMeshlet, quads - first)
            for (q in 0 until count) {
                val address = startAddress + (first + q).toLong() * quadBytes
                val offset = (first + q) * packedQuadBytes
                if (!D3D12CompactTerrainVertex.encodeQuad(address, output, offset, positions, q * 12)) {
                    D3D12CompactTerrainVertex.recycle(packed)
                    return null
                }
                directions[q] = quadDirection(positions, q * 12)
            }
            val runs = if (partition == Partition.DIRECTION_RUNS) scratch.splitDirectionRuns(count, quadsPerMeshlet / 4) else 1
            scratch.appendMeshlets(bounds, count, runs)
        }
        return Encoded(packed, Descriptors(bounds))
    }

    private fun overlapsSurface(a: Long, b: Long): Boolean {
        val directions = ((a or b) ushr 56).toInt()
        if (directions and BOUNDS_OUTSIDE_SECTION != 0) return true
        var positiveAxes = 0
        for (axis in 0..2) {
            val shift = axis * 8
            val lower = maxOf((a ushr shift).toInt() and 255, (b ushr shift).toInt() and 255)
            val upper = minOf((a ushr (shift + 32)).toInt() and 255, (b ushr (shift + 32)).toInt() and 255)
            if (lower > upper) return false
            if (lower < upper) positiveAxes++
        }
        return positiveAxes >= 2
    }

    private fun descriptor(start: Int, end: Int, positions: IntArray, directions: IntArray): Long {
        var mask = 0
        var minX = Int.MAX_VALUE
        var minY = Int.MAX_VALUE
        var minZ = Int.MAX_VALUE
        var maxX = Int.MIN_VALUE
        var maxY = Int.MIN_VALUE
        var maxZ = Int.MIN_VALUE
        for (quad in start until end) mask = mask or directions[quad]
        var corner = start * 12
        val limit = end * 12
        while (corner < limit) {
            val x = positions[corner]
            val y = positions[corner + 1]
            val z = positions[corner + 2]
            minX = minOf(minX, x)
            maxX = maxOf(maxX, x)
            minY = minOf(minY, y)
            maxY = maxOf(maxY, y)
            minZ = minOf(minZ, z)
            maxZ = maxOf(maxZ, z)
            corner += 3
        }
        if (minOf(minX, minY, minZ) < 0 || maxOf(maxX, maxY, maxZ) > SECTION_UNITS) mask = mask or BOUNDS_OUTSIDE_SECTION
        return packedBounds(
            packedWord(quantizeMin(minX), quantizeMin(minY), quantizeMin(minZ), end - start),
            packedWord(quantizeMax(maxX), quantizeMax(maxY), quantizeMax(maxZ), mask))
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

    // Compact positions use 15 fractional bits. Round bounds outwards before clamping to the section.
    private const val SECTION_UNITS = 16 * 32768
    private fun quantizeMin(value: Int): Int = value.coerceIn(0, SECTION_UNITS) * 255 / SECTION_UNITS

    private fun quantizeMax(value: Int): Int = (value.coerceIn(0, SECTION_UNITS) * 255 + SECTION_UNITS - 1) / SECTION_UNITS

    /** 量化值的反解（GLSL 侧应写成 `q / 15.9375`，与这里互为逆运算）。 */
    fun dequantize(q: Int): Float = (q and 0xFF) / QUANTIZE
}
