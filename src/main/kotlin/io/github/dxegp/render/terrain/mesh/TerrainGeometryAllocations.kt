package io.github.dxegp.render.terrain.mesh

import com.mojang.blaze3d.vertex.TlsfAllocator
import com.mojang.blaze3d.vertex.UberGpuBuffer
import com.mojang.renderpearl.api.buffers.GpuBuffer
import io.github.dxegp.d3d12.resource.D3D12GpuBuffer
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import net.minecraft.client.renderer.chunk.SectionMesh
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

sealed class TerrainGeometryReadFailure(message: String) : IllegalStateException(message) {
    class MissingAllocation(message: String) : TerrainGeometryReadFailure(message)
    class RangeMismatch(message: String) : TerrainGeometryReadFailure(message)
    class RetiredAllocation(message: String) : TerrainGeometryReadFailure(message)
}

interface TerrainGeometryAllocationOwner {
    val terrainGeometryAllocations: TerrainGeometryAllocations?
    fun attachTerrainGeometryAllocations(lock: ReentrantLock): TerrainGeometryAllocations
    val terrainGeometryBufferUsage: Int
}

interface TerrainIndexGeneration {
    fun rotateIndex(retirements: TerrainGeometryAllocations.Retirements)
}

interface TerrainGeometryExtractionSource {
    val terrainGeometryDispatcher: TerrainGeometryAllocations.Dispatcher?
    fun releaseTerrainView(releaseSections: Runnable)
}

class TerrainGeometryAllocations(private val lock: ReentrantLock) {
    internal val identity = nextOwnerIdentity.incrementAndGet()

    internal class Heap(val buffer: GpuBuffer, val region: AutoCloseable?) {
        val residentPage = region as? D3D12TerrainRegionPage
        private val returned = AtomicReference<Allocation?>()
        private val draining = AtomicBoolean()
        @Volatile var detached = false
            private set
        private var ranges = 0
        private var closed = false

        fun attachRange() {
            check(!detached)
            ranges = Math.incrementExact(ranges)
        }

        fun returnRange(fact: Allocation) {
            do {
                val head = returned.get()
                fact.nextReturned = head
            } while (!returned.compareAndSet(head, fact))
            if (detached) drainDetached()
        }

        fun detach() {
            check(!detached)
            detached = true
            drainDetached()
        }

        // Once detached there is no dispatcher left to collect the last fence returns.
        private fun drainDetached() {
            do {
                if (!draining.compareAndSet(false, true)) return
                try {
                    drain()
                    if (ranges == 0 && !closed) {
                        closed = true
                        buffer.close()
                    }
                } finally {
                    draining.set(false)
                }
            } while (returned.get() != null)
        }

        // The dispatcher owns TLSF until detach hands it to a single consumer.
        fun drain() {
            if (returned.get() == null) return
            var current = returned.getAndSet(null)
            while (current != null) {
                val fact = current
                current = fact.nextReturned
                fact.nextReturned = null
                fact.allocator.free(fact.allocation)
                check(--ranges >= 0)
            }
        }
    }

    class Allocation internal constructor(
        internal val owner: TerrainGeometryAllocations,
        internal val allocator: TlsfAllocator,
        internal val allocation: TlsfAllocator.Allocation,
        internal val heap: Heap,
        val offset: Long,
        val byteLength: Long,
        val capacity: Long,
        val generation: Long,
    ) {
        val buffer get() = heap.buffer
        // Only the extraction collector touches extractionRead, only the terminal release links nextReturned.
        // Only the dispatcher writes/reads the current row. Older recordings own their frozen row lists.
        internal var residentGroup: D3D12TerrainRegionPage.Region? = null
        internal var rowInRegion = -1
        internal val residentRow get() = residentGroup?.let { it.firstRow + rowInRegion } ?: -1
        internal val residentRegion get() = residentGroup?.maskIndex(rowInRegion) ?: -1
        internal var residentDraw: D3D12MeshDrawCapture.DrawSnapshot? = null
        internal var extractionRead: D3D12MeshDrawCapture.ExtractionRead? = null
        internal var nextReturned: Allocation? = null
        private val references = AtomicInteger(1)

        internal fun acquire() {
            while (true) {
                val count = references.get()
                if (count == 0) throw TerrainGeometryReadFailure.RetiredAllocation(
                    "Terrain allocation $generation has retired")
                check(count in 1 until Int.MAX_VALUE)
                if (references.compareAndSet(count, count + 1)) return
            }
        }

        internal fun release() {
            while (true) {
                val count = references.get()
                check(count > 0)
                if (!references.compareAndSet(count, count - 1)) continue
                if (count == 1) heap.returnRange(this)
                return
            }
        }

        fun retainRead(): ReadLease {
            val lease = ReadLease(this)
            acquire()
            return lease
        }

        fun requireRange(actualBuffer: GpuBuffer, actualOffset: Long, length: Long) {
            if (buffer !== actualBuffer || offset != actualOffset || length <= 0L || length > byteLength) {
                throw TerrainGeometryReadFailure.RangeMismatch(
                    "Terrain allocation $generation expected buffer/offset/length ${System.identityHashCode(buffer)}/$offset/$byteLength, " +
                        "received ${System.identityHashCode(actualBuffer)}/$actualOffset/$length")
            }
        }
    }

    class ReadLease internal constructor(val allocation: Allocation) : AutoCloseable {
        private val closed = AtomicBoolean(false)

        override fun close() {
            if (closed.compareAndSet(false, true)) allocation.release()
        }
    }

    class Dispatcher(private val lock: ReentrantLock) {
        @Volatile internal var uploads = TerrainSectionUploads()
            private set
        private val retirements = Retirements()
        private var retiringView = false
        internal val releasingView get() = lock.isHeldByCurrentThread && retiringView

        fun tryUploadLoading(dispatcher: SectionRenderDispatcher) {
            if (!lock.tryLock()) return
            try {
                dispatcher.uploadTerrainBuffersToGpu()
            } finally {
                lock.unlock()
            }
        }

        internal fun prepareUploads() {
            check(lock.isHeldByCurrentThread)
            retirements.drain(256)
            uploads.drain(this)
        }

        internal fun releaseView(releaseSections: Runnable) {
            check(lock.isHeldByCurrentThread && !retiringView && !uploads.isClosed)
            retiringView = true
            try {
                // Reset cancels the tasks before a late worker can observe the next queue.
                releaseSections.run()
                uploads.close()
                for (layer in layers) {
                    if (layer == null) continue
                    (layer.vertex as D3D12TerrainVertexBuffer).rotatePages(retirements)
                    (layer.index as TerrainIndexGeneration).rotateIndex(retirements)
                }
                uploads = TerrainSectionUploads()
            } finally {
                retiringView = false
            }
        }

        internal fun close() {
            check(lock.isHeldByCurrentThread)
            uploads.close()
            retirements.close()
        }

        private class Layer {
            var vertex: UberGpuBuffer<SectionMesh>? = null
            var index: UberGpuBuffer<SectionMesh>? = null
        }

        private val layers = arrayOfNulls<Layer>(ChunkSectionLayer.entries.size)

        // All terms advance under copyLock. A view swap starts a new upload queue and revision domain.
        internal val residentRevision: Long
            get() {
                check(lock.isHeldByCurrentThread)
                var revision = 0L
                for (layer in layers) {
                    if (layer == null) continue
                    revision += (layer.vertex as D3D12TerrainVertexBuffer).residentRevision
                    revision += checkNotNull((layer.index as TerrainGeometryAllocationOwner).terrainGeometryAllocations).revision
                }
                return revision
            }

        internal fun vertexBuffer(layer: ChunkSectionLayer) =
            checkNotNull(layers[layer.ordinal]?.vertex) as D3D12TerrainVertexBuffer

        internal fun indexBuffer(layer: ChunkSectionLayer) = checkNotNull(layers[layer.ordinal]?.index)

        fun attachBuffer(layer: ChunkSectionLayer, buffer: UberGpuBuffer<SectionMesh>) {
            val adapter = buffer as TerrainGeometryAllocationOwner
            adapter.attachTerrainGeometryAllocations(lock)
            val buffers = layers[layer.ordinal] ?: Layer().also { layers[layer.ordinal] = it }
            when (adapter.terrainGeometryBufferUsage) {
                GpuBuffer.USAGE_VERTEX -> buffers.vertex = buffer
                GpuBuffer.USAGE_INDEX -> buffers.index = buffer
                else -> error("Unexpected terrain heap usage ${adapter.terrainGeometryBufferUsage}")
            }
        }

        fun compactAllocation(mesh: SectionMesh, layer: ChunkSectionLayer, draw: SectionMesh.SectionDraw): Allocation? {
            check(lock.isHeldByCurrentThread) { "Terrain extraction must hold dispatcher copyLock" }
            val buffers = layers[layer.ordinal] ?: return null
            if (draw.hasCustomIndexBuffer() && buffers.index?.getAllocation(mesh) == null) return null
            return (buffers.vertex as? D3D12TerrainVertexBuffer)?.compactAllocation(mesh)
        }

        internal fun residentAllocation(mesh: SectionMesh, layer: ChunkSectionLayer, draw: SectionMesh.SectionDraw,
            sectionNode: Long): Allocation? {
            check(lock.isHeldByCurrentThread) { "Terrain extraction must hold dispatcher copyLock" }
            val buffers = layers[layer.ordinal] ?: return null
            if (draw.hasCustomIndexBuffer() && buffers.index?.getAllocation(mesh) == null) return null
            return (buffers.vertex as? D3D12TerrainVertexBuffer)?.residentAllocation(mesh, draw, sectionNode)
        }

        internal fun indexRevision(layer: ChunkSectionLayer): Long {
            check(lock.isHeldByCurrentThread)
            val index = layers[layer.ordinal]?.index as? TerrainGeometryAllocationOwner ?: return 0L
            return checkNotNull(index.terrainGeometryAllocations).revision
        }

        internal fun indexedExposureRevision(layer: ChunkSectionLayer): Long {
            check(lock.isHeldByCurrentThread)
            return (layers[layer.ordinal]?.vertex as? D3D12TerrainVertexBuffer)?.indexedExposureRevision ?: 0L
        }

        fun captureReads(mesh: SectionMesh, layer: ChunkSectionLayer,
            slice: SectionRenderDispatcher.RenderSectionBufferSlice, customIndexBytes: Long): List<Allocation>? {
            if (slice.vertexBuffer() !is D3D12GpuBuffer) return null
            check(lock.isHeldByCurrentThread) { "Terrain extraction must hold dispatcher copyLock" }
            val buffers = layers[layer.ordinal] ?: throw TerrainGeometryReadFailure.MissingAllocation("No terrain heaps for $layer")
            val vertex = findAllocation(buffers.vertex, mesh, layer, "vertex")
            vertex.requireRange(slice.vertexBuffer(), slice.vertexBufferOffset(), vertex.byteLength)
            val index = if (customIndexBytes > 0L) {
                val allocation = findAllocation(buffers.index, mesh, layer, "index")
                val buffer = slice.indexBuffer()
                    ?: throw TerrainGeometryReadFailure.MissingAllocation("No custom index buffer for $layer")
                allocation.requireRange(buffer, slice.indexBufferOffset(), customIndexBytes)
                allocation
            } else null
            return if (index == null) listOf(vertex) else listOf(vertex, index)
        }

        private fun findAllocation(buffer: UberGpuBuffer<SectionMesh>?, mesh: SectionMesh,
            layer: ChunkSectionLayer, role: String): Allocation {
            val source = buffer ?: throw TerrainGeometryReadFailure.MissingAllocation("No $role heap for $layer")
            val allocation = source.getAllocation(mesh)
                ?: throw TerrainGeometryReadFailure.MissingAllocation("No $role allocation for $layer mesh ${System.identityHashCode(mesh)}")
            return (source as TerrainGeometryAllocationOwner).terrainGeometryAllocations?.requireAllocation(allocation)
                ?: throw TerrainGeometryReadFailure.MissingAllocation("No $role allocation owner for $layer")
        }
    }

    private val heaps = IdentityHashMap<GpuBuffer, Heap>()
    private val detachedBuffers = java.util.WeakHashMap<GpuBuffer, Unit>()
    @Volatile private var activePages = emptyArray<Heap>()
    private val allocations = ConcurrentHashMap<TlsfAllocator.Allocation, Allocation>()
    private var retired = false
    private var revision = 0L

    internal fun drainReturnedRanges() {
        check(lock.isHeldByCurrentThread)
        for (page in activePages) page.drain()
    }

    class Retirements : AutoCloseable {
        private val pending = ArrayDeque<TerrainGeometryAllocations>()
        private var ranges: MutableIterator<Allocation>? = null

        fun enqueue(owner: TerrainGeometryAllocations) {
            check(owner.lock.isHeldByCurrentThread && !owner.retired)
            owner.retired = true
            pending.addLast(owner)
        }

        internal fun drain(limit: Int) {
            var remaining = limit
            while (pending.isNotEmpty() && remaining > 0) {
                val owner = pending.first()
                check(owner.lock.isHeldByCurrentThread)
                val iterator = ranges ?: owner.allocations.values.iterator().also { ranges = it }
                while (remaining > 0 && iterator.hasNext()) {
                    val fact = iterator.next()
                    iterator.remove()
                    fact.release()
                    if (!fact.heap.detached) fact.heap.drain()
                    remaining--
                }
                if (iterator.hasNext()) return
                for (page in owner.activePages) {
                    page.region?.close()
                    page.detach()
                }
                pending.removeFirst()
                ranges = null
            }
        }

        override fun close() {
            while (pending.isNotEmpty()) drain(Int.MAX_VALUE)
        }
    }

    fun reserveUpload(allocator: TlsfAllocator, allocation: TlsfAllocator.Allocation,
        buffer: GpuBuffer, byteLength: Long, region: AutoCloseable? = null): Allocation? = lock.withLock {
        if (buffer !is D3D12GpuBuffer) return@withLock null
        check(!retired && !allocation.isFreed && !buffer.isClosed && buffer !in detachedBuffers) { "Cannot publish retired terrain geometry" }
        require(byteLength in 1L..allocation.size && allocation.offsetFromHeap in 0L..(buffer.size() - byteLength))
        check(!allocations.containsKey(allocation)) { "Terrain allocation was published twice" }
        val heap = heaps[buffer] ?: Heap(buffer, region).also {
            heaps[buffer] = it
            activePages = heaps.values.toTypedArray()
        }
        val fact = Allocation(this, allocator, allocation, heap, allocation.offsetFromHeap,
            byteLength, allocation.size, nextGeneration.incrementAndGet())
        heap.attachRange()
        allocations[allocation] = fact
        revision++
        fact
    }

    fun requireAllocation(allocation: TlsfAllocator.Allocation): Allocation =
        allocations[allocation] ?: throw TerrainGeometryReadFailure.MissingAllocation(
            "Unregistered terrain allocation at ${allocation.offsetFromHeap}")

    fun retireAllocation(allocation: TlsfAllocator.Allocation): Boolean = lock.withLock {
        val fact = allocations.remove(allocation) ?: return@withLock false
        revision++
        fact.release()
        if (!fact.heap.detached) fact.heap.drain()
        true
    }

    fun nextGenerationOwner(): TerrainGeometryAllocations {
        check(lock.isHeldByCurrentThread && retired)
        return TerrainGeometryAllocations(lock)
    }

    fun retireAll() = lock.withLock {
        if (retired) return@withLock
        retired = true
        revision++
        for (fact in allocations.values) fact.release()
        allocations.clear()
        drainReturnedRanges()
    }

    fun closeHeap(buffer: GpuBuffer): Boolean = lock.withLock {
        val heap = heaps.remove(buffer) ?: return@withLock buffer in detachedBuffers
        detachedBuffers[buffer] = Unit
        activePages = heaps.values.toTypedArray()
        heap.detach()
        true
    }

    internal fun retainGroup(group: List<Allocation>): AutoCloseable {
        val lease = ReadGroupLease(group)
        var retained = 0
        try {
            for (index in group.indices) {
                val fact = group[index]
                require(fact.owner === this)
                fact.acquire()
                retained++
            }
        } catch (failure: Throwable) {
            for (index in 0 until retained) group[index].release()
            throw failure
        }
        return lease
    }

    private class ReadGroupLease(private val group: List<Allocation>) : AutoCloseable {
        private val closed = AtomicBoolean(false)

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            for (index in group.indices) group[index].release()
        }
    }

    private companion object {
        val nextGeneration = AtomicLong()
        val nextOwnerIdentity = AtomicLong()
    }
}
