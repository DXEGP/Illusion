package io.github.dxegp.d3d12.command

import io.github.dxegp.d3d12.backend.D3D12BindingPacket
import io.github.dxegp.d3d12.backend.D3D12CompiledRenderPipeline
import io.github.dxegp.d3d12.ffi.MCDR_ABI
import io.github.dxegp.d3d12.ffi.MCDRLayout
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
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
    }

    private var arena: Arena? = null
    private var storage = MemorySegment.NULL
    private var buffer = ByteBuffer.allocate(0)
    private var size = 0
    private var failure: Throwable? = null
    private val pipelines = Collections.newSetFromMap(IdentityHashMap<D3D12CompiledRenderPipeline, Boolean>())

    fun retainPipeline(owner: D3D12CompiledRenderPipeline) {
        if (owner in pipelines) return
        owner.retainPass()
        pipelines.add(owner)
    }

    fun pipeline(handle: Long, depth: Boolean) {
        check(handle != 0L) { "Missing graphics pipeline handle" }
        append(Opcode.PIPELINE, 12) {
            putLong(handle)
            putInt(if (depth) 1 else 0)
        }
    }

    fun viewport(x: Int, y: Int, width: Int, height: Int) {
        append(Opcode.VIEWPORT, 16) {
            putInt(x).putInt(y).putInt(width).putInt(height)
        }
    }

    fun scissor(x: Int, y: Int, width: Int, height: Int) {
        append(Opcode.SCISSOR, 16) {
            putInt(x).putInt(y).putInt(width).putInt(height)
        }
    }

    fun vertexBuffer(handle: Long, slot: Int, offset: Long, length: Long, stride: Int) {
        append(Opcode.VERTEX_BUFFER, 32) {
            putLong(handle).putLong(offset).putLong(length).putInt(slot).putInt(stride)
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
                putInt(packet.types[index]).putInt(packet.texelFormats[index])
                putLong(packet.buffers[index]).putLong(packet.views[index])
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
            putInt(count).putInt(instances).putInt(first).putInt(firstInstance)
        }
    }

    fun drawIndexed(count: Int, instances: Int, first: Int, baseVertex: Int, firstInstance: Int) {
        append(Opcode.DRAW_INDEXED, 20) {
            putInt(count).putInt(instances).putInt(first).putInt(baseVertex).putInt(firstInstance)
        }
    }

    fun indirect(handle: Long, offset: Long, count: Int, kind: DrawKind) {
        append(Opcode.INDIRECT, 24) {
            putLong(handle).putLong(offset).putInt(count).putInt(kind.value)
        }
    }

    enum class DrawKind(val value: Int, val elements: Int) {
        DIRECT(0, 2),
        INDEXED(1, 3),
    }

    fun multiDraw(kind: DrawKind, parameters: IntArray, count: Int, instances: Int, firstInstance: Int) {
        val elements = Math.multiplyExact(count, kind.elements)
        val bytes = Math.multiplyExact(Math.addExact(elements, 3), Int.SIZE_BYTES)
        append(Opcode.MULTI_DRAW, bytes) {
            putInt(instances).putInt(firstInstance).putInt(kind.value)
            for (index in 0 until elements) putInt(parameters[index])
        }
    }

    fun flush() {
        failure?.let { throw it }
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
        size = 0
        failure = null
        for (pipeline in pipelines) pipeline.releasePass()
        pipelines.clear()
    }

    override fun close() {
        discard()
        arena?.close()
        arena = null
    }

    private inline fun append(opcode: Opcode, payloadBytes: Int, write: ByteBuffer.() -> Unit) {
        failure?.let { throw it }
        val payloadEnd = Math.addExact(Math.addExact(size, 8), payloadBytes)
        val commandEnd = Math.addExact(payloadEnd, 7) and -8
        if (commandEnd > buffer.capacity()) grow(commandEnd)
        buffer.position(size)
        buffer.putInt(opcode.value).putInt(payloadBytes)
        buffer.write()
        check(buffer.position() == payloadEnd) { "Incorrect render pass command size for ${opcode.name}" }
        size = commandEnd
    }

    private fun grow(required: Int) {
        val capacity = maxOf(required.toLong(), buffer.capacity() * 2L, 16L * 1024).coerceAtMost(Int.MAX_VALUE.toLong())
        val nextArena = Arena.ofShared()
        val nextStorage = try {
            nextArena.allocate(capacity, 8L).also {
                if (size != 0) MemorySegment.copy(storage, 0L, it, 0L, size.toLong())
            }
        } catch (failure: Throwable) {
            nextArena.close()
            throw failure
        }
        arena?.close()
        arena = nextArena
        storage = nextStorage
        buffer = nextStorage.asByteBuffer().order(ByteOrder.nativeOrder())
    }
}
