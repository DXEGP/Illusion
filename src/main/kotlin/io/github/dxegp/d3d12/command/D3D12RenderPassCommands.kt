package io.github.dxegp.d3d12.command

import io.github.dxegp.d3d12.backend.D3D12BindingLayout
import io.github.dxegp.d3d12.backend.D3D12BindingPacket
import io.github.dxegp.d3d12.backend.D3D12CompiledRenderPipeline
import io.github.dxegp.d3d12.ffi.MCDR_ABI
import io.github.dxegp.d3d12.ffi.MCDRLayout
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.IntBuffer
import java.util.IdentityHashMap

internal class D3D12RenderPassCommands(private val context: MCDR_ABI.CommandContextHandle) : AutoCloseable {
    private enum class Opcode(val value: Int) {
        PIPELINE(1),
        SCISSOR(2),
        VIEWPORT(3),
        VERTEX_BUFFER(4),
        INDEX_BUFFER(5),
        DESCRIPTORS(6),
        CONSTANTS(7),
        DRAW(8),
        DRAW_INDEXED(9),
        INDIRECT(10),
        MULTI_DRAW(11),
        TERRAIN_LAYER(12),
    }

    private fun ByteBuffer.putPair(low: Int, high: Int): ByteBuffer =
        putLong((low.toLong() and 0xffffffffL) or (high.toLong() shl 32))

    private var storage = MemorySegment.NULL
    private var buffer = ByteBuffer.allocate(0)
    private var words = buffer.asIntBuffer()
    private var batchScratch: IntBuffer? = null
    private var size = 0
    private var failure: Throwable? = null
    private var terrainRasterHandle = 0L
    private var terrainRasterDepth = false
    private val pipelines = ArrayList<D3D12CompiledRenderPipeline>(8)

    // Layouts contain no pipeline or resource owners. Each push rewrites every live slot before copying it.
    private val packets = IdentityHashMap<D3D12BindingLayout, D3D12BindingPacket>()

    init {
        grow(16 * 1024)
    }

    fun bindingPacket(layout: D3D12BindingLayout): D3D12BindingPacket {
        packets[layout]?.let { return it }
        if (packets.size >= 128) packets.clear()
        return D3D12BindingPacket(layout).also { packets[layout] = it }
    }

    fun retainPipeline(owner: D3D12CompiledRenderPipeline) {
        for (index in pipelines.lastIndex downTo 0) {
            if (pipelines[index] === owner) return
        }
        pipelines.ensureCapacity(pipelines.size + 1)
        owner.retainPass()
        pipelines.add(owner)
    }

    // A terrain layer may still issue ordinary indexed geometry after the mesh dispatch.
    fun deferTerrainRaster(handle: Long, depth: Boolean) {
        failure?.let { throw it }
        check(handle != 0L) { "Missing terrain raster pipeline" }
        terrainRasterHandle = handle
        terrainRasterDepth = depth
    }

    fun pipeline(handle: Long, depth: Boolean) {
        check(handle != 0L) { "Missing graphics pipeline handle" }
        terrainRasterHandle = 0L
        append(Opcode.PIPELINE, 12) {
            putLong(handle)
            putInt(if (depth) 1 else 0)
        }
    }

    fun viewport(x: Int, y: Int, width: Int, height: Int) {
        append(Opcode.VIEWPORT, 16) {
            putPair(x, y).putPair(width, height)
        }
    }

    fun scissor(x: Int, y: Int, width: Int, height: Int) {
        append(Opcode.SCISSOR, 16) {
            putPair(x, y).putPair(width, height)
        }
    }

    fun vertexBuffer(handle: Long, slot: Int, offset: Long, length: Long, stride: Int) {
        append(Opcode.VERTEX_BUFFER, 32) {
            putLong(handle).putLong(offset).putLong(length).putPair(slot, stride)
        }
    }

    fun indexBuffer(handle: Long, type: Int) {
        append(Opcode.INDEX_BUFFER, 12) {
            putLong(handle).putInt(type)
        }
    }

    fun descriptors(packet: D3D12BindingPacket) {
        val bytes = Math.multiplyExact(packet.entries.size, MCDRLayout.BINDING_SLOT.byteSize().toInt())
        append(Opcode.DESCRIPTORS, bytes) {
            for (index in packet.entries.indices) {
                putPair(packet.types[index], packet.texelFormats[index])
                putLong(packet.buffers[index]).putLong(packet.views[index]).putLong(packet.samplers[index])
                putLong(packet.offsets[index]).putLong(packet.lengths[index])
            }
        }
    }

    fun constants(data: ByteBuffer) {
        val bytes = data.remaining()
        append(Opcode.CONSTANTS, bytes) {
            val destination = position()
            put(destination, data, data.position(), bytes)
            position(destination + bytes)
        }
    }

    fun draw(count: Int, instances: Int, first: Int, firstInstance: Int) {
        append(Opcode.DRAW, 16) {
            putPair(count, instances).putPair(first, firstInstance)
        }
    }

    fun drawIndexed(count: Int, instances: Int, first: Int, baseVertex: Int, firstInstance: Int) {
        append(Opcode.DRAW_INDEXED, 20) {
            putPair(count, instances).putPair(first, baseVertex).putInt(firstInstance)
        }
    }

    fun indirect(handle: Long, offset: Long, count: Int, kind: DrawKind) {
        append(Opcode.INDIRECT, 24) {
            putLong(handle).putLong(offset).putPair(count, kind.value)
        }
    }

    enum class DrawKind(val value: Int, val elements: Int) {
        DIRECT(0, 2),
        INDEXED(1, 3);

        fun checkParameters(source: IntBuffer, count: Int): Int {
            val required = Math.multiplyExact(count, elements)
            if (source.remaining() < required) throw java.nio.BufferUnderflowException()
            return required
        }
    }

    fun batchParameters(elements: Int): IntBuffer {
        val existing = batchScratch
        if (existing != null && existing.capacity() >= elements) return existing.clear().limit(elements)
        return IntBuffer.allocate(elements).also { batchScratch = it }
    }

    fun multiDraw(kind: DrawKind, parameters: IntBuffer, count: Int, instances: Int, firstInstance: Int) {
        val elements = Math.multiplyExact(count, kind.elements)
        val bytes = Math.multiplyExact(Math.addExact(elements, 3), Int.SIZE_BYTES)
        append(Opcode.MULTI_DRAW, bytes) {
            putPair(instances, firstInstance).putInt(kind.value)
            val start = parameters.position()
            words.put(position() / Int.SIZE_BYTES, parameters, start, elements)
            parameters.position(start + elements)
            position(position() + elements * Int.SIZE_BYTES)
        }
    }

    fun drawTerrainLayer(batch: Long) {
        check(batch != 0L) { "Missing terrain layer" }
        append(Opcode.TERRAIN_LAYER, Long.SIZE_BYTES) { putLong(batch) }
        // The visibility owner can retire the handle as soon as this draw returns.
        flush()
    }

    fun flushBeforeTerrain() {
        terrainRasterHandle = 0L
        flush()
    }

    fun flush() {
        failure?.let { throw it }
        if (terrainRasterHandle != 0L) pipeline(terrainRasterHandle, terrainRasterDepth)
        if (size == 0) return
        try {
            MCDR_ABI.D3D12ReplayRenderPassV1(context, storage, size, MCDR_ABI.RenderPassReplay.CONTINUE)
        } catch (replayFailure: Throwable) {
            failure = replayFailure
            throw replayFailure
        } finally {
            size = 0
        }
    }

    fun finish(declaredPass: Long) {
        try {
            failure?.let { throw it }
            MCDR_ABI.D3D12ReplayRenderPassV1(context, storage, size, MCDR_ABI.RenderPassReplay.END, declaredPass)
        } finally {
            discard()
        }
    }

    fun discard() {
        terrainRasterHandle = 0L
        size = 0
        failure = null
        while (pipelines.isNotEmpty()) pipelines.removeLast().releasePass()
    }

    override fun close() {
        discard()
        packets.clear()
        batchScratch = null
        storage = MemorySegment.NULL
        buffer = ByteBuffer.allocate(0)
        words = buffer.asIntBuffer()
    }

    private inline fun append(opcode: Opcode, payloadBytes: Int, write: ByteBuffer.() -> Unit) {
        failure?.let { throw it }
        if (terrainRasterHandle != 0L) pipeline(terrainRasterHandle, terrainRasterDepth)
        val payloadEnd = Math.addExact(Math.addExact(size, 8), payloadBytes)
        val commandEnd = Math.addExact(payloadEnd, 7) and -8
        if (commandEnd > buffer.capacity()) grow(commandEnd)
        buffer.position(size)
        buffer.putPair(opcode.value, payloadBytes)
        buffer.write()
        check(buffer.position() == payloadEnd) { "Incorrect render pass command size for ${opcode.name}" }
        size = commandEnd
    }

    private fun grow(required: Int) {
        val capacity = maxOf(required.toLong(), buffer.capacity() * 2L, 16L * 1024).coerceAtMost(Int.MAX_VALUE.toLong())
        // Replay consumes the stream before returning. Only the recorded resources are held through submission.
        val nextStorage = Arena.ofAuto().allocate(capacity, 8L)
        if (size != 0) MemorySegment.copy(storage, 0L, nextStorage, 0L, size.toLong())
        val nextBuffer = nextStorage.asByteBuffer().order(ByteOrder.LITTLE_ENDIAN)
        storage = nextStorage
        buffer = nextBuffer
        words = nextBuffer.asIntBuffer()
    }
}
