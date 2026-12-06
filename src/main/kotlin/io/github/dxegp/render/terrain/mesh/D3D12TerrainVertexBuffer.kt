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

internal class D3D12TerrainVertexBuffer(private val layerLabel: String, private val layer: ChunkSectionLayer, private val pageSize: Int, alignment: Int,
    private val staging: StagingBuffer, private val lock: ReentrantLock,
    private val uploadEncoder: (StagingBuffer.Uploader) -> CommandEncoder) :
    UberGpuBuffer<SectionMesh>(layerLabel, GpuBuffer.USAGE_VERTEX, pageSize, alignment, staging), TerrainGeometryAllocationOwner {
    private val pages = D3D12TerrainVertexPages(pageSize.toLong(), alignment, lock)
    private val originals = D3D12TerrainVertexPages(4L * 1024 * 1024, alignment, lock, pages.leases,
        D3D12TerrainVertexPages.RangeReuse.FRESH_CPU_WRITES, growthPageBytes = 16L * 1024 * 1024,
        indexedExposure = pages.indexedExposure)
    private val compactPages = D3D12TerrainVertexPages(4L * 1024 * 1024, D3D12CompactTerrainVertex.STRIDE, lock,
        growthPageBytes = 16L * 1024 * 1024,
        residentLayer = layer.takeIf { (D3D12AdapterInfo.current?.resourceBindingTier ?: 0) >= 3 })
    private val staged = LinkedHashMap<SectionMesh, StagedVertexUpload>()
    private var pendingOriginalBytes = 0L
    private var closed = false

    private class StagedVertexUpload(val source: StagingBuffer.BufferHandle?, val originalBytes: Long, val uploaded: () -> Unit)

    override val terrainGeometryAllocations get() = pages.leases
    override val terrainGeometryBufferUsage get() = GpuBuffer.USAGE_VERTEX

    override fun attachTerrainGeometryAllocations(lock: ReentrantLock): TerrainGeometryAllocations {
        check(this.lock === lock)
        return pages.leases
    }

    override fun <U : SectionMesh> addAllocation(allocationKey: U, callback: UploadCallback<U>,
        buffer: ByteBuffer): Boolean = lock.withLock {
        if (closed) return@withLock false
        val geometry = (allocationKey as? D3D12SectionGeometryOwner)?.d3d12Geometry?.snapshot(layer)
        val stageMapped = geometry?.compactUpload != null && D3D12Settings.meshTerrain && !layer.translucent() &&
            allocationKey.getSectionDraw(layer)?.hasCustomIndexBuffer() == false && !RenderSystem.isOnRenderThread() &&
            originals.allocation(allocationKey) == null && pages.allocation(allocationKey) == null && allocationKey !in staged
        val byteLength = buffer.remaining().toLong()
        if (stageMapped && pendingOriginalBytes > 0 && pendingOriginalBytes + byteLength > pageSize) return@withLock false
        val source = if (stageMapped) {
            originals.upload(allocationKey, byteLength, { capacity ->
                D3D12GpuBuffer.createCpuInitializedVertexPage(capacity, "Terrain $layerLabel indexed vertices")
            }) { destination ->
                (destination.buffer as D3D12GpuBuffer).writeUnpublishedVertices(destination.offset, buffer)
            }
            null
        } else staging.tryAppend(buffer) ?: return@withLock false
        val pending = StagedVertexUpload(source, if (stageMapped) byteLength else 0L) { callback.bufferHasBeenUploaded(allocationKey) }
        val previous = staged.put(allocationKey, pending)
        if (previous != null && previous.source == null) originals.retire(allocationKey)
        pendingOriginalBytes += pending.originalBytes - (previous?.originalBytes ?: 0L)
        previous?.source?.close()
        true
    }

    override fun uploadStagedAllocations(gpuDevice: GpuDevice, uploader: StagingBuffer.Uploader): Boolean = lock.withLock {
        if (closed) return@withLock false
        uploader.checkValidFor(staging)
        val encoder = uploadEncoder(uploader)
        val memory = encoder.transientMemory() as D3D12TransientMemory
        var grew = false
        while (staged.isNotEmpty()) {
            val [mesh, pending] = staged.entries.first()
            val geometry = (mesh as? D3D12SectionGeometryOwner)?.d3d12Geometry?.snapshot(layer)
            val compact = geometry?.compactUpload
            fun uploadCompact() {
                if (compact == null) {
                    compactPages.retire(mesh)
                    return
                }
                val added = compactPages.upload(mesh, compact.remaining().toLong(), { capacity ->
                    gpuDevice.createBuffer({ "Terrain $layerLabel compact vertices" },
                        GpuBuffer.USAGE_VERTEX or GpuBuffer.USAGE_COPY_SRC or GpuBuffer.USAGE_COPY_DST or
                            D3D12GpuBuffer.USAGE_TERRAIN_RAW_SRV, capacity) as D3D12GpuBuffer
                }) { destination ->
                    memory.retainUploadDestination(destination, destination::retainRead)
                    encoder.writeToBuffer(destination.buffer.slice(destination.offset, destination.byteLength), compact.duplicate())
                }
                grew = grew || added
            }
            val source = pending.source
            if (source == null) {
                uploadCompact()
            } else {
                val added = pages.upload(mesh, source.size(), ::createOriginalPage) { destination ->
                    memory.retainUploadDestination(destination, destination::retainRead)
                    uploader.copyTo(source, destination.buffer, destination.offset)
                    uploadCompact()
                }
                grew = grew || added
                originals.retire(mesh)
            }
            geometry?.compactUpload = null
            staged.remove(mesh)
            pendingOriginalBytes -= pending.originalBytes
            source?.close()
            pending.uploaded()
        }
        compactPages.relocateSparsePage { source, destination ->
            memory.retainUploadDestination(source, source::retainRead)
            memory.retainUploadDestination(destination, destination::retainRead)
            encoder.copyToBuffer(source.buffer.slice(source.offset, source.byteLength),
                destination.buffer.slice(destination.offset, destination.byteLength))
        }
        originals.releaseEmptyPages()
        val releasedCompact = compactPages.releaseEmptyPages()
        pages.releaseEmptyPages() || releasedCompact || grew
    }

    private fun createOriginalPage(capacity: Long) = D3D12GpuBuffer(
        GpuBuffer.USAGE_VERTEX or GpuBuffer.USAGE_COPY_SRC or GpuBuffer.USAGE_COPY_DST, capacity, "Terrain $layerLabel vertices")

    // SectionRenderDispatcher also exposes the published slice to callers holding its lock on a worker.
    override fun getAllocation(allocationKey: SectionMesh): TlsfAllocator.Allocation? = lock.withLock {
        if ((staged[allocationKey]?.originalBytes ?: 0L) > 0L) null
        else pages.allocation(allocationKey) ?: originals.allocation(allocationKey)
    }

    override fun getGpuBuffer(allocation: TlsfAllocator.Allocation): GpuBuffer = pages.exposeIndexedBuffer(allocation)

    fun compactAllocation(mesh: SectionMesh): TerrainGeometryAllocations.Allocation? {
        val compact = compactPages.publishedAllocation(mesh) ?: return null
        // RenderPearl callers can write anywhere in an exposed buffer. Their indexed page becomes authoritative.
        if (pages.indexedBufferExposed(mesh)) return null
        return compact
    }

    fun captureResident(mesh: SectionMesh, draw: SectionMesh.SectionDraw, sectionNode: Long, fade: Float,
        extraction: D3D12MeshDrawCapture.ResidentExtraction): Boolean {
        val geometry = (mesh as? D3D12SectionGeometryOwner)?.d3d12Geometry ?: return false
        if (geometry.sectionNode != sectionNode || geometry.snapshot(layer)?.indexCount != draw.indexCount()) return false
        val compact = compactAllocation(mesh) ?: return false
        val region = compactPages.regionPage(compact) ?: return false
        return extraction.add(region, compact, fade)
    }

    override fun removeAllocation(allocationKey: SectionMesh) = lock.withLock {
        staged.remove(allocationKey)?.let { pending ->
            pendingOriginalBytes -= pending.originalBytes
            pending.source?.close()
        }
        originals.retire(allocationKey)
        pages.retire(allocationKey)
        compactPages.retire(allocationKey)
    }

    override fun printStatistics() = pages.printStatistics("Terrain $layerLabel vertices")

    override fun close() = lock.withLock {
        if (closed) return@withLock
        closed = true
        for (pending in staged.values) pending.source?.close()
        staged.clear()
        pendingOriginalBytes = 0
        originals.close()
        pages.close()
        compactPages.close()
    }
}
