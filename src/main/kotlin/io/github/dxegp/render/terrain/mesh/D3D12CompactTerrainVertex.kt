package io.github.dxegp.render.terrain.mesh

import java.lang.invoke.MethodHandles
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicReferenceArray
import org.lwjgl.system.MemoryUtil

internal object D3D12CompactTerrainVertex {
    const val STRIDE = 20

    private const val MIN_SHIFT = 8
    private const val MAX_SHIFT = 19
    private const val MAX_BUCKET_BYTES = 4 * 1024 * 1024
    private val returned = Array(MAX_SHIFT - MIN_SHIFT + 1) { index ->
        val capacity = minOf(64, MAX_BUCKET_BYTES ushr (index + MIN_SHIFT))
        check(capacity.countOneBits() == 1) { "Compact vertex pool requires power-of-two buckets" }
        AtomicReferenceArray<ByteBuffer>(capacity)
    }

    private inline fun AtomicReferenceArray<ByteBuffer>.scan(visit: (Int) -> Unit) {
        val mask = length() - 1
        // Spread consecutive workers across cache lines while retaining every slot on wraparound.
        val start = Thread.currentThread().threadId().toInt() * 17
        for (step in 0..mask) visit((start + step) and mask)
    }

    fun acquire(vertexCount: Int): ByteBuffer {
        val size = Math.multiplyExact(vertexCount, STRIDE)
        val shift = maxOf(MIN_SHIFT, Int.SIZE_BITS - (size - 1).countLeadingZeroBits())
        if (shift > MAX_SHIFT) return ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
        val bucket = returned[shift - MIN_SHIFT]
        bucket.scan { slot ->
            val buffer = bucket.getOpaque(slot) ?: return@scan
            if (bucket.compareAndSet(slot, buffer, null)) return buffer.clear().limit(size)
        }
        return ByteBuffer.allocate(1 shl shift).order(ByteOrder.LITTLE_ENDIAN).limit(size)
    }

    // Only the CPU copy returns here. The submission owns a separate mapped staging range.
    fun recycle(buffer: ByteBuffer) {
        val size = buffer.capacity()
        if (size > (1 shl MAX_SHIFT)) return
        check(size >= (1 shl MIN_SHIFT) && size.countOneBits() == 1 && !buffer.isDirect)
        val bucket = returned[size.countTrailingZeroBits() - MIN_SHIFT]
        bucket.scan { slot ->
            if (bucket.getOpaque(slot) == null && bucket.compareAndSet(slot, null, buffer)) return
        }
    }

    private val words = MethodHandles.byteArrayViewVarHandle(LongArray::class.java, ByteOrder.LITTLE_ENDIAN)
    private val lights = MethodHandles.byteArrayViewVarHandle(IntArray::class.java, ByteOrder.LITTLE_ENDIAN)

    fun encodeQuad(address: Long, output: ByteArray, offset: Int, positions: IntArray, first: Int): Boolean {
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
            val x = MemoryUtil.memGetFloat(start)
            val y = MemoryUtil.memGetFloat(start + 4)
            val z = MemoryUtil.memGetFloat(start + 8)
            if (!(x >= -8f && x < 24f && y >= -8f && y < 24f && z >= -8f && z < 24f)) return false
            val qx = ((x.toDouble() + 8.0) * 32768.0).toInt()
            val qy = ((y.toDouble() + 8.0) * 32768.0).toInt()
            val qz = ((z.toDouble() + 8.0) * 32768.0).toInt()
            val corner = first + vertex * 3
            positions[corner] = qx - 8 * 32768
            positions[corner + 1] = qy - 8 * 32768
            positions[corner + 2] = qz - 8 * 32768
            val high = (qx ushr 10) or (qy and 0xffc00) or ((qz ushr 10) shl 20)
            val low = (qx and 1023) or ((qy and 1023) shl 10) or ((qz and 1023) shl 20)
            val light = MemoryUtil.memGetInt(start + 24)
            val block = light and 0xffff
            val sky = light ushr 16
            if (block > 240 || sky > 240) return false
            val color = MemoryUtil.memGetInt(start + 12).toLong() and 0xffffffffL
            val u = texture(MemoryUtil.memGetFloat(start + 16), centerU)
            val v = texture(MemoryUtil.memGetFloat(start + 20), centerV)
            val destination = offset + vertex * STRIDE
            words.set(output, destination, high.toLong() or (low.toLong() shl 32))
            words.set(output, destination + 8, color or (u.toLong() shl 32) or (v.toLong() shl 48))
            lights.set(output, destination + 16, (block + 8) or ((sky + 8) shl 8))
        }
        return true
    }

    private fun texture(value: Float, center: Float): Int {
        // Validated nonnegative UVs keep the half step exact, including the float just below a tie.
        val quantized = ((value * 65536f).toInt() + 1) ushr 1
        // Both encodings fit 16 bits, including the upper endpoint (32768 -> 65535).
        return if (quantized == 0 || (quantized < 32767 && value < center)) quantized + 1
            else quantized + 32767
    }
}
