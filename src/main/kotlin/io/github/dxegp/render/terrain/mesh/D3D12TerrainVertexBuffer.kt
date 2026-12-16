package io.github.dxegp.render.terrain.mesh

import com.mojang.blaze3d.systems.RenderSystem
import io.github.dxegp.config.D3D12Settings
import io.github.dxegp.d3d12.device.D3D12AdapterInfo
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import com.mojang.blaze3d.vertex.StagingBuffer
import com.mojang.blaze3d.vertex.TlsfAllocator
import com.mojang.blaze3d.vertex.UberGpuBuffer
import com.mojang.renderpearl.api.buffers.GpuBuffer
import com.mojang.renderpearl.api.device.GpuDevice
import com.mojang.renderpearl.api.commands.CommandEncoder
import io.github.dxegp.d3d12.resource.D3D12GpuBuffer
import io.github.dxegp.d3d12.resource.D3D12TransientMemory
import net.minecraft.client.renderer.chunk.SectionMesh
import java.nio.ByteBuffer
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal class D3D12TerrainVertexBuffer(private val layerLabel: String, private val layer: ChunkSectionLayer, private val pageSize: Int, private val alignment: Int,
    private val staging: StagingBuffer, private val lock: ReentrantLock,
    private val uploadEncoder: (StagingBuffer.Uploader) -> CommandEncoder) :
    UberGpuBuffer<SectionMesh>(layerLabel, GpuBuffer.USAGE_VERTEX, pageSize, alignment, staging), TerrainGeometryAllocationOwner {
    private inner class Pages {
        private val initialBytes = minOf(pageSize.toLong(), 4L * 1024 * 1024)
        private val growthBytes = minOf(pageSize.toLong(), 16L * 1024 * 1024)
        val pages = D3D12TerrainVertexPages(initialBytes, alignment, lock, growthPageBytes = growthBytes)
        val originals = D3D12TerrainVertexPages(initialBytes, alignment, lock, pages.leases,
            D3D12TerrainVertexPages.RangeReuse.FRESH_CPU_WRITES, growthPageBytes = growthBytes,
            indexedExposure = pages.indexedExposure)
        val compactPages = D3D12TerrainVertexPages(initialBytes, D3D12CompactTerrainVertex.STRIDE, lock,
            growthPageBytes = growthBytes,
            residentLayer = layer.takeIf { (D3D12AdapterInfo.current?.resourceBindingTier ?: 0) >= 3 })
    }

    private var generation = Pages()
    private val pages get() = generation.pages
    private val originals get() = generation.originals
    private val compactPages get() = generation.compactPages
    private val staged = LinkedHashMap<SectionMesh, StagedVertexUpload>()
    private val uploading = HashMap<SectionMesh, StagedVertexUpload>()
    private var pendingOriginalBytes = 0L
    private var closed = false

    private class StagedVertexUpload(val source: StagingBuffer.BufferHandle?,
        var original: D3D12TerrainVertexPages.Reservation?, val uploaded: () -> Unit) {
        val originalBytes = original?.allocation?.byteLength ?: 0L
    }

    private class VertexUpload(val mesh: SectionMesh, val pending: StagedVertexUpload,
        val geometry: D3D12SectionGeometry.LayerUpload?) {
        val compactData = geometry?.compactUpload
        var indexed: D3D12TerrainVertexPages.Reservation? = null
        var compact: D3D12TerrainVertexPages.Reservation? = null
    }

    val indexedExposureRevision get() = pages.indexedExposure.revision
    val residentRevision get() = compactPages.publicationRevision + indexedExposureRevision
    override val terrainGeometryAllocations get() = pages.leases
    override val terrainGeometryBufferUsage get() = GpuBuffer.USAGE_VERTEX

    override fun attachTerrainGeometryAllocations(lock: ReentrantLock): TerrainGeometryAllocations {
        check(this.lock === lock)
        return pages.leases
    }

    internal enum class Producer { RENDER, WORKER }

    override fun <U : SectionMesh> addAllocation(allocationKey: U, callback: UploadCallback<U>,
        buffer: ByteBuffer): Boolean = stage(allocationKey, callback, buffer,
            if (RenderSystem.isOnRenderThread()) Producer.RENDER else Producer.WORKER)

    internal fun <U : SectionMesh> stage(allocationKey: U, callback: UploadCallback<U>,
        buffer: ByteBuffer, producer: Producer): Boolean = lock.withLock {
        if (closed) return@withLock false
        val geometry = (allocationKey as? D3D12SectionGeometryOwner)?.d3d12Geometry?.snapshot(layer)
        val stageMapped = geometry?.compactUpload != null && D3D12Settings.meshTerrain && !layer.translucent() &&
            allocationKey.getSectionDraw(layer)?.hasCustomIndexBuffer() == false && producer == Producer.WORKER &&
            originals.publishedAllocation(allocationKey) == null && pages.publishedAllocation(allocationKey) == null &&
            allocationKey !in staged && allocationKey !in uploading
        val byteLength = buffer.remaining().toLong()
        if (stageMapped && pendingOriginalBytes > 0 && pendingOriginalBytes + byteLength > pageSize) return@withLock false
        val pending = if (stageMapped) {
            val reserved = originals.reserve(byteLength) { capacity ->
                D3D12GpuBuffer.createCpuInitializedVertexPage(capacity, "Terrain $layerLabel indexed vertices")
            }
            try {
                val destination = reserved.allocation
                (destination.buffer as D3D12GpuBuffer).writeUnpublishedVertices(destination.offset, buffer)
            } catch (failure: Throwable) {
                originals.discard(reserved)
                throw failure
            }
            StagedVertexUpload(null, reserved) { callback.bufferHasBeenUploaded(allocationKey) }
        } else {
            val source = staging.tryAppend(buffer) ?: return@withLock false
            StagedVertexUpload(source, null) { callback.bufferHasBeenUploaded(allocationKey) }
        }
        staged.put(allocationKey, pending)?.let(::closeStagedUpload)
        uploading.remove(allocationKey)
        pendingOriginalBytes += pending.originalBytes
        true
    }

    override fun uploadStagedAllocations(gpuDevice: GpuDevice, uploader: StagingBuffer.Uploader): Boolean = lock.withLock {
        if (closed) return@withLock false
        RenderSystem.assertOnRenderThread()
        uploader.checkValidFor(staging)
        val encoder = uploadEncoder(uploader)
        val memory = encoder.transientMemory() as D3D12TransientMemory
        check(uploading.isEmpty())
        val entries = if (staged.isEmpty()) emptyList() else staged.map { [mesh, pending] ->
            val geometry = (mesh as? D3D12SectionGeometryOwner)?.d3d12Geometry?.snapshot(layer)
            VertexUpload(mesh, pending, geometry)
        }
        val relocation = if (entries.isEmpty()) compactPages.reserveRelocation() else null
        var detached = false
        var moved = false
        var grew = false
        val indexedWrites = if (entries.isEmpty()) null else ArrayList<TerrainGeometryAllocations.Allocation>(entries.size)
        val compactWrites = if (entries.isEmpty()) null else ArrayList<TerrainGeometryAllocations.Allocation>(entries.size)
        try {
            for (entry in entries) {
                entry.indexed = entry.pending.source?.let { pages.reserve(it.size(), ::createOriginalPage) }
                entry.compact = entry.compactData?.let { data ->
                    compactPages.reserve(data.remaining().toLong()) { capacity ->
                        gpuDevice.createBuffer({ "Terrain $layerLabel compact vertices" },
                            GpuBuffer.USAGE_VERTEX or GpuBuffer.USAGE_COPY_SRC or GpuBuffer.USAGE_COPY_DST or
                                D3D12GpuBuffer.USAGE_TERRAIN_RAW_SRV, capacity) as D3D12GpuBuffer
                    }
                }
                entry.indexed?.let { checkNotNull(indexedWrites).add(it.allocation) }
                entry.compact?.let { checkNotNull(compactWrites).add(it.allocation) }
                grew = grew || entry.indexed?.grew == true || entry.compact?.grew == true
            }
            uploading.putAll(staged)
            staged.clear()
            detached = true

            if (entries.isNotEmpty() || relocation != null) {
                val holds = lock.holdCount
                repeat(holds) { lock.unlock() }
                try {
                    memory.beginTerrainCopies(entries.size)
                    // The submitted groups own these frozen lists through cancellation or fence completion.
                    if (!indexedWrites.isNullOrEmpty()) {
                        memory.retainUploadDestination(indexedWrites) { pages.leases.retainGroup(indexedWrites) }
                    }
                    if (!compactWrites.isNullOrEmpty()) {
                        memory.retainUploadDestination(compactWrites) { compactPages.leases.retainGroup(compactWrites) }
                    }
                    relocation?.let {
                        val source = it.source.allocation
                        val destination = it.destination.allocation
                        memory.retainUploadDestination(source, source::retainRead)
                        memory.retainUploadDestination(destination, destination::retainRead)
                    }
                    for (entry in entries) {
                        entry.indexed?.allocation?.let { destination ->
                            uploader.copyTo(checkNotNull(entry.pending.source), destination.buffer, destination.offset)
                        }
                        entry.compact?.allocation?.let { destination ->
                            val bytes = checkNotNull(entry.compactData)
                            check(bytes.remaining().toLong() == destination.byteLength)
                            check(memory.stageTerrainCopy(destination.buffer.slice(destination.offset, destination.byteLength), bytes))
                        }
                    }
                    if (relocation != null) {
                        val source = relocation.source.allocation
                        val destination = relocation.destination.allocation
                        encoder.copyToBuffer(source.buffer.slice(source.offset, source.byteLength),
                            destination.buffer.slice(destination.offset, destination.byteLength))
                    }
                    memory.flushTerrainCopies()
                } finally {
                    try {
                        if (memory.terrainCopiesActive) memory.discardTerrainCopies()
                    } finally {
                        repeat(holds) { lock.lock() }
                    }
                }
            }

            for (entry in entries) {
                val mesh = entry.mesh
                val pending = entry.pending
                if (closed || uploading.remove(mesh) !== pending || mesh.getSectionDraw(layer) == null) continue
                val geometry = (mesh as? D3D12SectionGeometryOwner)?.d3d12Geometry?.snapshot(layer)
                if (geometry !== entry.geometry) continue
                if (entry.compact == null) compactPages.retire(mesh) else {
                    compactPages.publish(mesh, checkNotNull(entry.compact))
                    entry.compact = null
                }
                val indexed = entry.indexed
                if (indexed == null) {
                    originals.publish(mesh, checkNotNull(pending.original))
                    pending.original = null
                } else {
                    pages.publish(mesh, indexed)
                    entry.indexed = null
                    originals.retire(mesh)
                }
                entry.geometry?.finishUpload()
                pending.uploaded()
            }
            if (relocation != null && !closed && relocation.mesh !in staged &&
                compactPages.publishedAllocation(relocation.mesh) === relocation.source.allocation) {
                compactPages.publish(relocation.mesh, relocation.destination)
                moved = true
            }
        } finally {
            for (entry in entries) {
                entry.indexed?.let(pages::discard)
                entry.compact?.let(compactPages::discard)
                if (!detached) continue
                if (!closed && uploading.remove(entry.mesh) === entry.pending) {
                    staged[entry.mesh] = entry.pending
                } else {
                    closeStagedUpload(entry.pending)
                }
            }
            uploading.clear()
            if (relocation != null) {
                if (!moved) compactPages.discard(relocation.destination)
                relocation.source.close()
            }
        }
        originals.releaseEmptyPages()
        val releasedCompact = compactPages.releaseEmptyPages()
        pages.releaseEmptyPages() || releasedCompact || grew
    }

    private fun createOriginalPage(capacity: Long) = D3D12GpuBuffer(
        GpuBuffer.USAGE_VERTEX or GpuBuffer.USAGE_COPY_SRC or GpuBuffer.USAGE_COPY_DST, capacity, "Terrain $layerLabel vertices")

    // SectionRenderDispatcher also exposes the published slice to callers holding its lock on a worker.
    override fun getAllocation(allocationKey: SectionMesh): TlsfAllocator.Allocation? = lock.withLock {
        pages.publishedAllocation(allocationKey)?.allocation ?: originals.publishedAllocation(allocationKey)?.allocation
    }

    override fun getGpuBuffer(allocation: TlsfAllocator.Allocation): GpuBuffer = pages.exposeIndexedBuffer(allocation)

    fun compactAllocation(mesh: SectionMesh): TerrainGeometryAllocations.Allocation? {
        val compact = compactPages.publishedAllocation(mesh) ?: return null
        // RenderPearl callers can write anywhere in an exposed buffer. Their indexed page becomes authoritative.
        if (pages.indexedBufferExposed(mesh)) return null
        return compact
    }

    fun residentAllocation(mesh: SectionMesh, draw: SectionMesh.SectionDraw, sectionNode: Long): TerrainGeometryAllocations.Allocation? {
        val geometry = (mesh as? D3D12SectionGeometryOwner)?.d3d12Geometry ?: return null
        if (geometry.sectionNode != sectionNode) return null
        val compact = compactAllocation(mesh) ?: return null
        val resident = compact.residentDraw ?: return null
        if (resident.geometry.indexCount != draw.indexCount() || resident.geometry !== geometry.snapshot(layer)) return null
        return compact
    }

    override fun removeAllocation(allocationKey: SectionMesh) = lock.withLock {
        staged.remove(allocationKey)?.let(::closeStagedUpload)
        uploading.remove(allocationKey)
        originals.retire(allocationKey)
        pages.retire(allocationKey)
        compactPages.retire(allocationKey)
    }

    override fun printStatistics() = pages.printStatistics("Terrain $layerLabel vertices")

    internal fun rotatePages(retirements: TerrainGeometryAllocations.Retirements) {
        check(lock.isHeldByCurrentThread && !closed && uploading.isEmpty())
        for (pending in staged.values) closeStagedUpload(pending)
        staged.clear()
        check(pendingOriginalBytes == 0L)
        // Mapped originals and indexed copies share one range owner.
        retirements.enqueue(pages.leases)
        retirements.enqueue(compactPages.leases)
        generation = Pages()
    }

    private fun closeStagedUpload(pending: StagedVertexUpload) {
        pendingOriginalBytes -= pending.originalBytes
        pending.original?.let(originals::discard)
        pending.source?.close()
    }

    override fun close() = lock.withLock {
        if (closed) return@withLock
        closed = true
        for (pending in staged.values) closeStagedUpload(pending)
        staged.clear()
        uploading.clear()
        originals.close()
        pages.close()
        compactPages.close()
    }
}
