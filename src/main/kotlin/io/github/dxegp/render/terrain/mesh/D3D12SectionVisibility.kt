package io.github.dxegp.render.terrain.mesh

import net.minecraft.client.renderer.chunk.VisibilitySet
import net.minecraft.core.Direction
import java.util.BitSet

/** A worker resolves one finished VisGraph at a time. Each frontier entry is a connected X mask. */
internal class D3D12SectionVisibility {
    private val open = IntArray(256)
    private val frontier = IntArray(4096)
    private var size = 0

    fun resolve(opaque: BitSet, empty: Int): VisibilitySet {
        val result = VisibilitySet()
        if (empty == 0) return result
        if (4096 - empty < 256) {
            result.setAll(true)
            return result
        }
        open.fill(0)
        var first = opaque.nextClearBit(0)
        while (first < 4096) {
            val stop = opaque.nextSetBit(first)
            val end = if (stop < 0) 4096 else stop
            while (first < end) {
                val row = first ushr 4
                val count = minOf(16 - (first and 15), end - first)
                open[row] = open[row] or (((1 shl count) - 1) shl (first and 15))
                first += count
            }
            if (end == 4096) break
            first = opaque.nextClearBit(end)
        }
        for (row in open.indices) {
            val edge = if (row < 16 || row >= 240 || (row and 15) == 0 || (row and 15) == 15) FULL else 0x8001
            while (true) {
                val seeds = open[row] and edge
                if (seeds == 0) break
                val faces = connectedFaces(row, seeds.takeLowestOneBit())
                if (faces == ALL_FACES) {
                    result.setAll(true)
                    return result
                }
                var remaining = faces
                while (remaining != 0) {
                    val from = Direction.entries[remaining.countTrailingZeroBits()]
                    var targets = remaining
                    while (targets != 0) {
                        result.set(from, Direction.entries[targets.countTrailingZeroBits()], true)
                        targets = targets and (targets - 1)
                    }
                    remaining = remaining and (remaining - 1)
                }
            }
        }
        return result
    }

    private fun connectedFaces(seedRow: Int, seed: Int): Int {
        size = 0
        visit(seedRow, seed)
        var faces = 0
        while (size != 0) {
            val entry = frontier[--size]
            val row = entry ushr 16
            val mask = entry and FULL
            if (mask and 1 != 0) faces = faces or WEST
            if (mask and 0x8000 != 0) faces = faces or EAST
            // VisGraph uses X/Z/Y. Neither row stride may wrap at a section boundary.
            if (row < 16) faces = faces or DOWN else visit(row - 16, mask)
            if (row >= 240) faces = faces or UP else visit(row + 16, mask)
            if (row and 15 == 0) faces = faces or NORTH else visit(row - 1, mask)
            if (row and 15 == 15) faces = faces or SOUTH else visit(row + 1, mask)
            if (faces == ALL_FACES) break
        }
        return faces
    }

    private fun visit(row: Int, incoming: Int) {
        val available = open[row]
        var reached = incoming and available
        if (reached == 0) return
        if (available == FULL) reached = FULL
        while (reached != available) {
            val next = (reached or (reached shl 1) or (reached ushr 1)) and available
            if (next == reached) break
            reached = next
        }
        // Mark before enqueueing. Every push consumes at least one of the 4096 cells.
        open[row] = available xor reached
        frontier[size++] = (row shl 16) or reached
    }

    companion object {
        val workers: ThreadLocal<D3D12SectionVisibility> = ThreadLocal.withInitial(::D3D12SectionVisibility)
        private const val FULL = 0xffff
        private val WEST = 1 shl Direction.WEST.ordinal
        private val EAST = 1 shl Direction.EAST.ordinal
        private val DOWN = 1 shl Direction.DOWN.ordinal
        private val UP = 1 shl Direction.UP.ordinal
        private val NORTH = 1 shl Direction.NORTH.ordinal
        private val SOUTH = 1 shl Direction.SOUTH.ordinal
        private val ALL_FACES = WEST or EAST or DOWN or UP or NORTH or SOUTH
    }
}
