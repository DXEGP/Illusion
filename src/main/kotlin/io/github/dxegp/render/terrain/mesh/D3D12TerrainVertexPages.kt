package io.github.dxegp.render.terrain.mesh

import com.mojang.blaze3d.vertex.TlsfAllocator
import com.mojang.renderpearl.api.buffers.GpuBuffer
import io.github.dxegp.d3d12.resource.D3D12GpuBuffer
import net.minecraft.client.renderer.chunk.SectionMesh
import java.util.IdentityHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal class D3D12TerrainVertexPages(private val pageBytes: Long, private val alignment: Int,
    private val lock: ReentrantLock, val leases: TerrainGeometryAllocations = TerrainGeometryAllocations(lock),
    private val reuse: RangeReuse = RangeReuse.AFTER_LEASES,
    private val growthPageBytes: Long = pageBytes) : AutoCloseable {
    enum class RangeReuse { AFTER_LEASES, FRESH_CPU_WRITES }
    private class Page(val buffer: D3D12GpuBuffer) : TlsfAllocator.Heap(buffer.size()) {
        val allocator = TlsfAllocator(this)
        val residents = LinkedHashMap<TerrainGeometryAllocations.Allocation, SectionMesh>()
        var indexedBufferExposed = false
        var liveBytes = 0L
    }

    private val pages = ArrayList<Page>()
    private val published = IdentityHashMap<SectionMesh, TerrainGeometryAllocations.Allocation>()
    private var closed = false
    private var relocationCursor = Int.MAX_VALUE

    fun upload(mesh: SectionMesh, byteLength: Long, createPage: (Long) -> D3D12GpuBuffer,
        recordCopy: (TerrainGeometryAllocations.Allocation) -> Unit): Boolean = lock.withLock {
        check(!closed) { "Terrain vertex pages are closed" }
        require(byteLength > 0L)
        var allocation = pages.firstNotNullOfOrNull { page ->
            if (reuse == RangeReuse.FRESH_CPU_WRITES && page.indexedBufferExposed) null
            else page.allocator.allocate(byteLength, alignment)
        }
        val grew = allocation == null
        if (allocation == null) {
            val paddedLength = Math.addExact(byteLength, alignment.toLong())
            val preferredSize = if (pages.isEmpty()) pageBytes else growthPageBytes
            val capacity = maxOf(preferredSize, Math.multiplyExact((paddedLength - 1L).takeHighestOneBit(), 2L))
            val page = Page(createPage(capacity))
            try {
                allocation = checkNotNull(page.allocator.allocate(byteLength, alignment))
                pages += page
            } catch (failure: Throwable) {
                page.buffer.close()
                throw failure
            }
        }

        recordAndPublish(mesh, allocation, byteLength, recordCopy)
        grew
    }

    private fun recordAndPublish(mesh: SectionMesh, allocation: TlsfAllocator.Allocation, byteLength: Long,
        recordCopy: (TerrainGeometryAllocations.Allocation) -> Unit) {
        val page = allocation.heap as Page
        val fact = try {
            checkNotNull(leases.reserveUpload(page.allocator, allocation, page.buffer, byteLength))
        } catch (failure: Throwable) {
            page.allocator.free(allocation)
            throw failure
        }
        try {
            recordCopy(fact)
        } catch (failure: Throwable) {
            leases.retireAllocation(allocation)
            throw failure
        }
        page.residents[fact] = mesh
        page.liveBytes += byteLength
        published.put(mesh, fact)?.let(::retireResident)
    }

    fun relocateSparsePage(recordCopy: (TerrainGeometryAllocations.Allocation, TerrainGeometryAllocations.Allocation) -> Unit): Boolean = lock.withLock {
        if (pages.size < 2) return@withLock false
        repeat(minOf(4, pages.size - 1)) {
            if (relocationCursor !in 1 until pages.size) relocationCursor = pages.lastIndex
            val sourceIndex = relocationCursor--
            val source = pages[sourceIndex]
            if (source.liveBytes == 0L || source.liveBytes > minOf(pageBytes / 4L, 1024L * 1024L)) return@repeat
            val [current, mesh] = source.residents.entries.first()
            for (index in (sourceIndex - 1) downTo (sourceIndex - 8).coerceAtLeast(0)) {
                val destination = pages[index].allocator.allocate(current.byteLength, alignment) ?: continue
                recordAndPublish(mesh, destination, current.byteLength) { recordCopy(current, it) }
                return@withLock true
            }
        }
        false
    }

    private fun retireResident(allocation: TerrainGeometryAllocations.Allocation) {
        val page = allocation.allocation.heap as Page
        page.liveBytes -= allocation.byteLength
        page.residents.remove(allocation)
        leases.retireAllocation(allocation.allocation)
    }

    fun allocation(mesh: SectionMesh): TlsfAllocator.Allocation? = lock.withLock { publishedAllocation(mesh)?.allocation }

    fun publishedAllocation(mesh: SectionMesh): TerrainGeometryAllocations.Allocation? {
        check(lock.isHeldByCurrentThread) { "Terrain page reads must hold dispatcher copyLock" }
        return published[mesh]
    }

    fun exposeIndexedBuffer(allocation: TlsfAllocator.Allocation): GpuBuffer = lock.withLock {
        val page = allocation.heap as Page
        // An external encoder can write the entire buffer. CPU producers must use another page from here.
        page.indexedBufferExposed = true
        buffer(allocation)
    }

    fun indexedBufferExposed(mesh: SectionMesh): Boolean {
        val allocation = publishedAllocation(mesh) ?: return false
        return (allocation.allocation.heap as Page).indexedBufferExposed
    }

    fun buffer(allocation: TlsfAllocator.Allocation): GpuBuffer = leases.requireAllocation(allocation).buffer

    fun retire(mesh: SectionMesh) = lock.withLock {
        published.remove(mesh)?.let(::retireResident)
        Unit
    }

    fun releaseEmptyPages(): Boolean = lock.withLock {
        var released = false
        val iterator = pages.iterator()
        var keptRegularPage = false
        while (iterator.hasNext()) {
            val page = iterator.next()
            val reusable = reuse == RangeReuse.AFTER_LEASES || !page.indexedBufferExposed
            if (reusable && !keptRegularPage && page.buffer.size() == pageBytes) {
                keptRegularPage = true
                continue
            }
            if (!page.allocator.isCompletelyFree) continue
            if (!leases.closeHeap(page.buffer)) page.buffer.close()
            iterator.remove()
            released = true
        }
        released
    }

    fun printStatistics(label: String) = lock.withLock {
        for ([index, page] in pages.withIndex()) page.allocator.printAllocatorStatistics("$label $index")
    }

    override fun close() = lock.withLock {
        if (closed) return@withLock
        closed = true
        for (allocation in published.values) retireResident(allocation)
        published.clear()
        for (page in pages) if (!leases.closeHeap(page.buffer)) page.buffer.close()
        pages.clear()
    }
}
