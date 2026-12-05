package io.github.dxegp.render.terrain.mesh

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.lwjgl.system.MemoryUtil
import kotlin.math.roundToInt

internal object D3D12CompactTerrainVertex {
    const val STRIDE = 20

    private const val QUAD_BYTES = 4 * D3D12TerrainVertexV1.STRIDE
    private const val PACKED_QUAD_BYTES = 4 * STRIDE

    fun encode(vertices: ByteBuffer): ByteBuffer? {
        require(vertices.isDirect && vertices.remaining() % QUAD_BYTES == 0)
        val quads = vertices.remaining() / QUAD_BYTES
        val output = ByteBuffer.allocate(quads * PACKED_QUAD_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        val base = MemoryUtil.memAddress(vertices)
        for (quad in 0 until quads) {
            if (!encodeQuad(base + quad.toLong() * QUAD_BYTES, output)) return null
        }
        return output.flip()
    }

    private fun encodeQuad(address: Long, output: ByteBuffer): Boolean {
        var centerU = 0f
        var centerV = 0f
        for (vertex in 0 until 4) {
            val start = address + vertex * D3D12TerrainVertexV1.STRIDE
            val u = MemoryUtil.memGetFloat(start + 16)
            val v = MemoryUtil.memGetFloat(start + 20)
            if (u !in 0f..1f || v !in 0f..1f) return false
            centerU += u * 0.25f
            centerV += v * 0.25f
        }
        for (vertex in 0 until 4) {
            val start = address + vertex * D3D12TerrainVertexV1.STRIDE
            var high = 0
            var low = 0
            for (axis in 0..2) {
                val pos = MemoryUtil.memGetFloat(start + axis * 4)
                if (!pos.isFinite() || pos < -8f || pos >= 24f) return false
                val quantized = ((pos.toDouble() + 8.0) * 32768.0).toInt()
                high = high or ((quantized ushr 10) shl (axis * 10))
                low = low or ((quantized and 1023) shl (axis * 10))
            }
            val block = MemoryUtil.memGetShort(start + 24).toInt()
            val sky = MemoryUtil.memGetShort(start + 26).toInt()
            if (block !in 0..240 || sky !in 0..240) return false
            output.putInt(high).putInt(low).putInt(MemoryUtil.memGetInt(start + 12))
            output.putShort(texture(MemoryUtil.memGetFloat(start + 16), centerU))
                .putShort(texture(MemoryUtil.memGetFloat(start + 20), centerV))
            output.putInt((block + 8) or ((sky + 8) shl 8))
        }
        return true
    }

    private fun texture(value: Float, center: Float): Short {
        val quantized = (value * 32768f).roundToInt()
        val bias = when (quantized) {
            0 -> 1
            32767, 32768 -> -1
            else -> if (value < center) 1 else -1
        }
        return (((quantized + bias) and 32767) or ((bias ushr 31) shl 15)).toShort()
    }

    fun shaderInput(name: String): String = when (name) {
        "Position" -> "compactPosition(address)"
        "Color" -> "meshReadUNorm8(address + 8u, 4u)"
        "UV0" -> "compactUV(address)"
        "UV2" -> "int2(meshReadUInt8(address + 16u, 2u).xy) - 8"
        else -> throw IllegalArgumentException("Compact terrain has no source for $name")
    }
}
