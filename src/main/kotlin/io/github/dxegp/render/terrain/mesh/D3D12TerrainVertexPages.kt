package io.github.dxegp.render.terrain.mesh

import com.mojang.blaze3d.vertex.TlsfAllocator
import com.mojang.renderpearl.api.buffers.GpuBuffer
import io.github.dxegp.d3d12.resource.D3D12GpuBuffer
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap
import net.minecraft.client.renderer.chunk.SectionMesh
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import java.util.IdentityHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal class D3D12TerrainVertexPages(private val pageBytes: Long, private val alignment: Int,
    private val lock: ReentrantLock, val leases: TerrainGeometryAllocations = TerrainGeometryAllocations(lock),
    private val reuse: RangeReuse = RangeReuse.AFTER_LEASES,
    private val growthPageBytes: Long = pageBytes,
    val indexedExposure: IndexedExposure = IndexedExposure(lock),
    private val residentLayer: ChunkSectionLayer? = null) : AutoCloseable {
    enum class RangeReuse { AFTER_LEASES, FRESH_CPU_WRITES }

    class IndexedExposure(private val lock: ReentrantLock) {
        private val residents = Reference2IntOpenHashMap<SectionMesh>()
        var revision = 0L
            private set

        operator fun contains(mesh: SectionMesh): Boolean {
            check(lock.isHeldByCurrentThread) { "Terrain page reads must hold dispatcher copyLock" }
            return residents.containsKey(mesh)
        }

        fun add(mesh: SectionMesh) {
            check(lock.isHeldByCurrentThread)
            if (residents.addTo(mesh, 1) == 0) revision++
        }

        fun remove(mesh: SectionMesh) {
            check(lock.isHeldByCurrentThread)
            val previous = residents.getInt(mesh)
            check(previous > 0)
            if (previous == 1) {
                residents.removeInt(mesh)
                revision++
            } else residents.put(mesh, previous - 1)
        }
    }

    private class Page(val buffer: D3D12GpuBuffer, val indexedExposure: IndexedExposure,
        val regions: D3D12TerrainRegionPage?) : TlsfAllocator.Heap(buffer.size()) {
        val allocator = TlsfAllocator(this)
        val residents = LinkedHashMap<TerrainGeometryAllocations.Allocation, SectionMesh>()
        var indexedBufferExposed = false
        var liveBytes = 0L
    }

    private val pages = ArrayList<Page>()
    private var writePage: Page? = null
    private val published = IdentityHashMap<SectionMesh, TerrainGeometryAllocations.Allocation>()
    private var closed = false
    private var relocationCursor = Int.MAX_VALUE
    var publicationRevision = 0L
        private set

    class Reservation(val allocation: TerrainGeometryAllocations.Allocation, val grew: Boolean)

    class Relocation(val mesh: SectionMesh, val source: TerrainGeometryAllocations.ReadLease,
        val destination: Reservation)

    fun reserve(byteLength: Long, createPage: (Long) -> D3D12GpuBuffer): Reservation {
        check(lock.isHeldByCurrentThread && !closed)
        require(byteLength > 0L)
        // Keep a burst of small writes on one page so it invalidates fewer candidate tables.
        val current = writePage
        if (current != null && (reuse == RangeReuse.AFTER_LEASES || !current.indexedBufferExposed)) {
            val range = current.allocator.allocate(byteLength, alignment)
            if (range != null) return Reservation(reserveRange(range, byteLength), false)
        }
        leases.drainReturnedRanges()
        for (index in pages.indices) {
            val page = pages[index]
            if (reuse == RangeReuse.FRESH_CPU_WRITES && page.indexedBufferExposed) continue
            val range = page.allocator.allocate(byteLength, alignment) ?: continue
            writePage = page
            return Reservation(reserveRange(range, byteLength), false)
        }

        val paddedLength = Math.addExact(byteLength, alignment.toLong())
        val preferredSize = if (pages.isEmpty()) pageBytes else growthPageBytes
        val capacity = maxOf(preferredSize, Math.multiplyExact((paddedLength - 1L).takeHighestOneBit(), 2L))
        val page = Page(createPage(capacity), indexedExposure, residentLayer?.let(::D3D12TerrainRegionPage))
        val fact = try {
            reserveRange(checkNotNull(page.allocator.allocate(byteLength, alignment)), byteLength)
        } catch (failure: Throwable) {
            page.buffer.close()
            throw failure
        }
        pages += page
        writePage = page
        return Reservation(fact, true)
    }

    private fun reserveRange(allocation: TlsfAllocator.Allocation, byteLength: Long): TerrainGeometryAllocations.Allocation {
        val page = allocation.heap as Page
        return try {
            checkNotNull(leases.reserveUpload(page.allocator, allocation, page.buffer, byteLength, page.regions))
        } catch (failure: Throwable) {
            page.allocator.free(allocation)
            throw failure
        }
    }

    fun publish(mesh: SectionMesh, reservation: Reservation) {
        check(lock.isHeldByCurrentThread && !closed)
        val fact = reservation.allocation
        val page = fact.allocation.heap as Page
        if (page.regions != null) {
            val geometry = (mesh as? D3D12SectionGeometryOwner)?.d3d12Geometry
            val node = geometry?.sectionNode
            if (node != null) geometry.snapshot(page.regions.layer)?.let { page.regions.publish(node, it, fact) }
        }
        page.residents[fact] = mesh
        if (page.indexedBufferExposed) indexedExposure.add(mesh)
        page.liveBytes += fact.byteLength
        publicationRevision++
        published.put(mesh, fact)?.let(::retireResident)
    }

    fun discard(reservation: Reservation) {
        check(lock.isHeldByCurrentThread)
        leases.retireAllocation(reservation.allocation.allocation)
    }

    fun reserveRelocation(): Relocation? {
        check(lock.isHeldByCurrentThread && !closed)
        leases.drainReturnedRanges()
        if (pages.size < 2) return null
        repeat(minOf(4, pages.size - 1)) {
            if (relocationCursor !in 1 until pages.size) relocationCursor = pages.lastIndex
            val sourceIndex = relocationCursor--
            val source = pages[sourceIndex]
            if (source.liveBytes == 0L || source.liveBytes > minOf(pageBytes / 4L, 1024L * 1024L)) return@repeat
            val [current, mesh] = source.residents.entries.first()
            for (index in (sourceIndex - 1) downTo (sourceIndex - 8).coerceAtLeast(0)) {
                val destination = pages[index].allocator.allocate(current.byteLength, alignment) ?: continue
                val reserved = Reservation(reserveRange(destination, current.byteLength), false)
                return Relocation(mesh, current.retainRead(), reserved)
            }
        }
        return null
    }

    private fun retireResident(allocation: TerrainGeometryAllocations.Allocation) {
        val page = allocation.allocation.heap as Page
        page.liveBytes -= allocation.byteLength
        val mesh = checkNotNull(page.residents.remove(allocation))
        publicationRevision++
        page.regions?.retire(allocation)
        if (page.indexedBufferExposed) indexedExposure.remove(mesh)
        leases.retireAllocation(allocation.allocation)
    }

    fun allocation(mesh: SectionMesh): TlsfAllocator.Allocation? = lock.withLock { publishedAllocation(mesh)?.allocation }

    fun publishedAllocation(mesh: SectionMesh): TerrainGeometryAllocations.Allocation? {
        check(lock.isHeldByCurrentThread) { "Terrain page reads must hold dispatcher copyLock" }
        return published[mesh]
    }

    fun exposeIndexedBuffer(allocation: TlsfAllocator.Allocation): GpuBuffer = lock.withLock {
        val page = allocation.heap as Page
        val buffer = buffer(allocation)
        // An external encoder can write the entire buffer. CPU producers must use another page from here.
        if (!page.indexedBufferExposed) {
            for (mesh in page.residents.values) page.indexedExposure.add(mesh)
            page.indexedBufferExposed = true
        }
        buffer
    }

    fun indexedBufferExposed(mesh: SectionMesh): Boolean = mesh in indexedExposure

    fun buffer(allocation: TlsfAllocator.Allocation): GpuBuffer = leases.requireAllocation(allocation).buffer

    fun retire(mesh: SectionMesh) = lock.withLock {
        published.remove(mesh)?.let(::retireResident)
        Unit
    }

    fun releaseEmptyPages(): Boolean = lock.withLock {
        leases.drainReturnedRanges()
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
            if (writePage === page) writePage = null
            if (!leases.closeHeap(page.buffer)) page.buffer.close()
            page.regions?.close()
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
        for (page in pages) {
            if (!leases.closeHeap(page.buffer)) page.buffer.close()
            page.regions?.close()
        }
        writePage = null
        pages.clear()
    }
}
