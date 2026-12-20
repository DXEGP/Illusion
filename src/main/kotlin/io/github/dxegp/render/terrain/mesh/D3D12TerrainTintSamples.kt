package io.github.dxegp.render.terrain.mesh

import net.minecraft.core.BlockPos
import net.minecraft.util.ARGB
import net.minecraft.util.LinearCongruentialGenerator
import net.minecraft.world.level.ColorResolver
import net.minecraft.world.level.biome.BiomeManager

internal class D3D12TerrainTintSamples(private val source: BiomeManager, seed: Long) {
    // Workers retain numeric coordinates only. Biome holders must always come from the current chunk.
    private val workers = ThreadLocal.withInitial { Coordinates(seed) }

    fun blend(pos: BlockPos, radius: Int, resolver: ColorResolver): Int {
        val coordinates = workers.get()
        val entries = coordinates.entries
        val centerX = pos.x
        val y = pos.y
        val centerZ = pos.z
        var redBlue = 0
        var green = 0
        for (dz in -radius..radius) {
            val z = centerZ + dz
            for (dx in -radius..radius) {
                val x = centerX + dx
                val slot = ((x + 32 * z + 173 * y) and (SLOTS - 1)) * STRIDE
                if (entries[slot] != x || entries[slot + 1] != y || entries[slot + 2] != z) {
                    coordinates.select(slot, x, y, z)
                }
                val biome = source.getNoiseBiomeAtQuart(entries[slot + 3], entries[slot + 4], entries[slot + 5])
                val color = resolver.getColor(biome.value(), x.toDouble(), z.toDouble())
                redBlue += color and 0xff00ff
                green += ARGB.green(color)
            }
        }
        val width = radius * 2 + 1
        val count = width * width
        return ARGB.color((redBlue ushr 16) / count, green / count, (redBlue and 0xffff) / count)
    }

    private class Coordinates(private val seed: Long) {
        val entries = IntArray(SLOTS * STRIDE)
        private val corners = IntArray(CORNERS * 3) { Int.MIN_VALUE }
        private val jitter = DoubleArray(CORNERS * 3)

        init {
            // Only the origin can match a zero-filled key, and it always hashes to slot zero.
            select(0, 0, 0, 0)
        }

        fun select(slot: Int, x: Int, y: Int, z: Int) {
            val baseX = (x - 2) shr 2
            val baseY = (y - 2) shr 2
            val baseZ = (z - 2) shr 2
            val fractionX = ((x - 2) and 3) * 0.25
            val fractionY = ((y - 2) and 3) * 0.25
            val fractionZ = ((z - 2) and 3) * 0.25
            var closest = Double.POSITIVE_INFINITY
            var selected = 0
            // BiomeManager breaks ties by corner order and sums squared distances in Z, Y, X order.
            for (corner in 0 until 8) {
                val dx = corner ushr 2
                val dy = (corner ushr 1) and 1
                val dz = corner and 1
                val qx = baseX + dx
                val qy = baseY + dy
                val qz = baseZ + dz
                val key = ((qx + 16 * qz + 67 * qy) and (CORNERS - 1)) * 3
                if (corners[key] != qx || corners[key + 1] != qy || corners[key + 2] != qz) {
                    updateCorner(key, qx, qy, qz)
                }
                val rx = fractionX - dx + jitter[key]
                val ry = fractionY - dy + jitter[key + 1]
                val rz = fractionZ - dz + jitter[key + 2]
                val distance = rz * rz + ry * ry + rx * rx
                if (distance < closest) {
                    selected = corner
                    closest = distance
                }
            }
            entries[slot] = x
            entries[slot + 1] = y
            entries[slot + 2] = z
            entries[slot + 3] = baseX + (selected ushr 2)
            entries[slot + 4] = baseY + ((selected ushr 1) and 1)
            entries[slot + 5] = baseZ + (selected and 1)
        }

        private fun updateCorner(key: Int, x: Int, y: Int, z: Int) {
            var state = seed
            repeat(2) {
                state = LinearCongruentialGenerator.next(state, x.toLong())
                state = LinearCongruentialGenerator.next(state, y.toLong())
                state = LinearCongruentialGenerator.next(state, z.toLong())
            }
            corners[key] = x
            corners[key + 1] = y
            corners[key + 2] = z
            jitter[key] = fiddle(state)
            state = LinearCongruentialGenerator.next(state, seed)
            jitter[key + 1] = fiddle(state)
            jitter[key + 2] = fiddle(LinearCongruentialGenerator.next(state, seed))
        }

        private fun fiddle(state: Long) = (((state ushr 24) and 1023L) / 1024.0 - 0.5) * 0.9
    }

    private companion object {
        const val SLOTS = 1024
        const val STRIDE = 6
        const val CORNERS = 256
    }
}
