package io.github.dxegp.render.terrain.mesh

import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import net.minecraft.client.renderer.chunk.CompiledSectionMesh
import net.minecraft.client.renderer.chunk.SectionCompiler
import net.minecraft.client.renderer.chunk.SectionMesh
import org.lwjgl.system.MemoryUtil
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReferenceArray

interface TerrainSectionTarget {
    val terrainDispatcher: TerrainGeometryAllocations.Dispatcher?
    fun currentTerrainMesh(): SectionMesh
    fun publishTerrainMesh(mesh: SectionMesh)
    fun discardTerrainMesh(mesh: SectionMesh)
}

internal class TerrainSectionUploads : AutoCloseable {
    private val pending = ConcurrentLinkedQueue<Upload>()
    private val budget = LoadingBudget()
    private val storage = TerrainUploadStorage()
    // Render-thread ownership continues after the copied bytes have been returned.
    private val staged = LinkedHashSet<Upload>()
    private val capacity = Semaphore(MAX_BLOCKS, true)
    @Volatile var isClosed = false
        private set

    private class Layer(val layer: ChunkSectionLayer, var vertices: ByteBuffer?, val indices: ByteBuffer?)

    private enum class Kind { COMPILE, EMPTY, SORT }

    private inner class Upload(val target: TerrainSectionTarget, val mesh: CompiledSectionMesh,
        val cancelled: AtomicBoolean, val kind: Kind) {
        private val sorted get() = kind == Kind.SORT
        val layers = ArrayList<Layer>()
        var storage: ByteBuffer? = null
        var blocks = 0
        private var cursor = 0
        private var outstanding = 0
        private var finished = false

        fun append(layer: ChunkSectionLayer, vertices: ByteBuffer?, indices: ByteBuffer?) {
            require(vertices != null || indices != null)
            fun copy(source: ByteBuffer): ByteBuffer {
                val bytes = checkNotNull(storage)
                val start = bytes.position()
                val count = source.remaining()
                val view = bytes.slice(start, count)
                bytes.put(start, source, source.position(), count)
                bytes.position(start + count)
                outstanding++
                return view
            }
            layers.add(Layer(layer, vertices?.let(::copy), indices?.let(::copy)))
        }

        private fun obsolete(): Boolean {
            if (finished) return true
            if (sorted) return cancelled.get() || target.currentTerrainMesh() !== mesh
            if (!cancelled.get()) return false
            discard()
            return true
        }

        fun discard() {
            if (finished) return
            finished = true
            if (sorted) return
            if (staged.remove(this)) target.discardTerrainMesh(mesh) else mesh.close()
        }

        private fun complete() {
            if (--outstanding != 0) return
            finished = true
            if (!sorted) {
                check(staged.remove(this))
                target.publishTerrainMesh(mesh)
            }
        }

        fun stage(dispatcher: TerrainGeometryAllocations.Dispatcher): Boolean {
            if (obsolete()) return true
            if (layers.isEmpty()) {
                finished = true
                if (kind == Kind.EMPTY) {
                    mesh.close()
                    target.publishTerrainMesh(CompiledSectionMesh.EMPTY)
                } else {
                    target.publishTerrainMesh(mesh)
                }
                return true
            }
            // A full staging buffer retries the same upload from its current layer.
            if (!sorted) staged.add(this)
            while (cursor < layers.size) {
                val part = layers[cursor]
                val layer = part.layer
                val vertices = part.vertices
                if (vertices != null) {
                    val accepted = dispatcher.vertexBuffer(layer).stage(mesh, {
                        if (!obsolete()) {
                            mesh.setVertexBufferUploaded(layer)
                            complete()
                        }
                    }, vertices, D3D12TerrainVertexBuffer.Producer.WORKER)
                    if (!accepted) return false
                    part.vertices = null
                }
                val index = part.indices
                if (index == null) {
                    mesh.setIndexBufferUploaded(layer)
                } else {
                    val accepted = dispatcher.indexBuffer(layer).addAllocation(mesh, {
                        if (!obsolete()) {
                            mesh.setIndexBufferUploaded(layer)
                            complete()
                        }
                    }, index)
                    if (!accepted) return false
                }
                cursor++
            }
            return true
        }
    }

    fun submit(target: TerrainSectionTarget, mesh: CompiledSectionMesh, results: SectionCompiler.Results,
        cancelled: AtomicBoolean): Boolean {
        var accepted = false
        try {
            val empty = results.renderedLayers.isEmpty() && results.blockEntities.isEmpty()
            val upload = Upload(target, mesh, cancelled, if (empty) Kind.EMPTY else Kind.COMPILE)
            val size = results.renderedLayers.values.sumOf { part ->
                part.vertexBuffer().remaining().toLong() + (part.indexBuffer()?.remaining() ?: 0)
            }
            accepted = enqueue(upload, Math.toIntExact(size)) {
                for ([layer, part] in results.renderedLayers) {
                    upload.append(layer, part.vertexBuffer(), part.indexBuffer())
                }
            }
            return accepted
        } finally {
            if (!accepted) mesh.close()
            results.release()
        }
    }

    fun submitSort(target: TerrainSectionTarget, mesh: CompiledSectionMesh, index: ByteBuffer,
        cancelled: AtomicBoolean): Boolean {
        val upload = Upload(target, mesh, cancelled, Kind.SORT)
        val accepted = enqueue(upload, index.remaining()) {
            upload.append(ChunkSectionLayer.TRANSLUCENT, null, index)
        }
        if (!accepted) cancelled.set(true)
        return accepted
    }

    private inline fun enqueue(upload: Upload, bytes: Int, copy: () -> Unit): Boolean {
        var published = false
        try {
            if (isClosed || upload.cancelled.get()) return false
            // Only workers wait for staging space. Disposal returns every permit, including late publishers.
            val size = storage.capacityFor(bytes)
            val blocks = (((size - 1) shr TerrainUploadStorage.BLOCK_SHIFT) + 1).coerceIn(1, MAX_BLOCKS)
            // Cancellation can happen without another upload, e.g. during a world change.
            while (!capacity.tryAcquire(blocks, 10, TimeUnit.MILLISECONDS)) {
                if (isClosed || upload.cancelled.get()) return false
            }
            upload.blocks = blocks
            if (isClosed || upload.cancelled.get()) return false
            if (bytes > 0) upload.storage = storage.acquire(size)?.limit(bytes) ?: return false
            copy()
            pending.add(upload)
            published = true
            if (isClosed && pending.remove(upload)) {
                published = false
                return false
            }
            return true
        } finally {
            if (!published && upload.blocks > 0) releaseStorage(upload)
        }
    }

    private fun releaseStorage(upload: Upload) {
        upload.storage?.let(storage::release)
        upload.storage = null
        upload.layers.clear()
        capacity.release(upload.blocks)
    }

    internal class LoadingBudget {
        private var bytesLeft = LOADING_BYTES
        private var batches = 0

        fun reset() {
            bytesLeft = LOADING_BYTES
            batches = 0
        }

        fun admit(bytes: Int): Boolean {
            require(bytes >= 0)
            if (batches == LOADING_BATCHES || batches > 0 && bytes > bytesLeft) return false
            bytesLeft -= bytes
            batches++
            return true
        }
    }

    fun drain(dispatcher: TerrainGeometryAllocations.Dispatcher) {
        // Only new worker requests consume the budget. Synchronous staging still flushes on every call.
        budget.reset()
        // A resize can leave a partially published batch. Let its callbacks finish first.
        val finishingBatch = staged.isNotEmpty()
        if (finishingBatch && pending.peek() !in staged) return
        var remaining = MAX_BLOCKS - capacity.availablePermits()
        while (remaining > 0) {
            val upload = pending.peek() ?: return
            if (!budget.admit(upload.storage?.limit() ?: 0)) return
            var consumed = true
            try {
                consumed = upload.stage(dispatcher)
                if (!consumed) return
            } catch (failure: Throwable) {
                upload.discard()
                throw failure
            } finally {
                if (consumed) {
                    check(pending.poll() === upload)
                    remaining -= upload.blocks
                    releaseStorage(upload)
                }
            }
            if (finishingBatch) return
        }
    }

    override fun close() {
        isClosed = true
        storage.close()
        while (true) {
            val upload = pending.poll() ?: break
            try {
                upload.discard()
            } finally {
                releaseStorage(upload)
            }
        }
        while (staged.isNotEmpty()) staged.first().discard()
    }

    private companion object {
        const val MAX_BLOCKS = 16 * 1024
        const val LOADING_BYTES = 8L * 1024 * 1024
        const val LOADING_BATCHES = 48
    }
}

// CPU scratch only. StagingBuffer copies from a direct buffer before the queue returns it.
internal class TerrainUploadStorage : AutoCloseable {
    private val bins = Array(MAX_CACHED_SHIFT - BLOCK_SHIFT + 1) { index ->
        AtomicReferenceArray<ByteBuffer>(minOf(64, MAX_BIN_BYTES ushr (index + BLOCK_SHIFT)))
    }
    @Volatile private var closed = false

    fun capacityFor(bytes: Int): Int {
        require(bytes >= 0)
        if (bytes == 0 || bytes > (1 shl MAX_CACHED_SHIFT)) return bytes
        return 1 shl maxOf(BLOCK_SHIFT, Int.SIZE_BITS - (bytes - 1).countLeadingZeroBits())
    }

    fun acquire(size: Int): ByteBuffer? {
        require(size > 0 && size == capacityFor(size))
        if (closed) return null
        if (size <= (1 shl MAX_CACHED_SHIFT)) {
            val bin = bins[size.countTrailingZeroBits() - BLOCK_SHIFT]
            for (slot in 0 until bin.length()) {
                val buffer = bin.getOpaque(slot) ?: continue
                if (bin.compareAndSet(slot, buffer, null)) return buffer.clear()
            }
        }
        return MemoryUtil.memAlloc(size)
    }

    fun release(buffer: ByteBuffer) {
        val size = buffer.capacity()
        if (!closed && size <= (1 shl MAX_CACHED_SHIFT)) {
            val bin = bins[size.countTrailingZeroBits() - BLOCK_SHIFT]
            for (slot in 0 until bin.length()) {
                if (bin.getOpaque(slot) != null || !bin.compareAndSet(slot, null, buffer)) continue
                // A late publisher must reclaim its own return if close already drained this slot.
                if (closed && bin.compareAndSet(slot, buffer, null)) MemoryUtil.memFree(buffer)
                return
            }
        }
        MemoryUtil.memFree(buffer)
    }

    override fun close() {
        closed = true
        for (bin in bins) {
            for (slot in 0 until bin.length()) bin.getAndSet(slot, null)?.let { MemoryUtil.memFree(it) }
        }
    }

    companion object {
        const val BLOCK_SHIFT = 12
        private const val MAX_CACHED_SHIFT = 19
        private const val MAX_BIN_BYTES = 2 * 1024 * 1024
    }
}
