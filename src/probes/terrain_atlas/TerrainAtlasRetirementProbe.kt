package io.github.dxegp.render.terrain.mesh

import com.mojang.renderpearl.api.buffers.GpuBuffer
import com.mojang.blaze3d.vertex.TlsfAllocator
import net.minecraft.client.renderer.DynamicGpuData
import io.github.dxegp.d3d12.resource.D3D12GpuBuffer
import java.util.concurrent.locks.ReentrantLock
import io.github.dxegp.d3d12.ffi.MCDR_ABI
import io.github.dxegp.d3d12.resource.D3D12TransientMemory
import kotlin.concurrent.withLock

private fun geometry(generation: Long, meshlets: Int) = D3D12SectionGeometry.LayerUpload(
    generation, "SOLID", meshlets * 6, meshlets * 112, meshlets * 24,
    List(meshlets) { quad -> D3D12MeshletBuilder.Meshlet(quad, 1, 0, 0, 0, 255, 255, 255, 1) })

fun main() {
    val context = 41L
    val staging = D3D12TransientMemory(context, Runnable {})
    val residency = D3D12MeshletResidency()
    val original = geometry(1L, 65_536)
    val addition = geometry(2L, 1)
    val overflow = geometry(3L, 131_072)
    val abandoned = geometry(4L, 262_144)
    fun collect() {
        staging.allocateStaging(4L, 4L, GpuBuffer.USAGE_COPY_SRC, 0L, 1L).close()
    }
    fun latestAtlas(): Long = MCDR_ABI.buffers.entries.last { it.value.usage == GpuBuffer.USAGE_COPY_DST }.key
    fun destroys(handle: Long): Int = MCDR_ABI.buffers.getValue(handle).destroys

    val sectionStaging = D3D12TransientMemory(context + 1, Runnable {})
    val sectionResidency = D3D12MeshletResidency()
    val vertex = D3D12GpuBuffer(GpuBuffer.USAGE_VERTEX, 256L, "terrain vertices")
    val allocator = TlsfAllocator(TlsfAllocator.Heap(256))
    val owner = TerrainGeometryAllocations(ReentrantLock())
    val allocation = checkNotNull(owner.reserveUpload(allocator, checkNotNull(allocator.allocate(112, 20)), vertex, 112))
    val draw = D3D12MeshDrawCapture.DrawSnapshot(0, DynamicGpuData.ChunkSectionInfo(16, 0, 0, 1f), addition, allocation)
    val batch = D3D12MeshDrawCapture.Batch(listOf(draw))
    fun tables(selection: D3D12MeshDrawCapture.Batch) = checkNotNull(selection.prepareTables("SOLID", vertex, 0L,
        context + 1, sectionStaging, sectionResidency))
    val firstTable = tables(batch)
    fun bytes(table: D3D12MeshDrawCapture.BatchTables): ByteArray {
        val slice = table.sections
        val buffer = MCDR_ABI.buffers.getValue((slice.buffer() as D3D12GpuBuffer).handle()).bytes
        return ByteArray(slice.length().toInt()).also { buffer.get(slice.offset().toInt(), it) }
    }
    val firstBytes = bytes(firstTable)
    check(tables(batch) === firstTable)
    val moved = tables(D3D12MeshDrawCapture.Batch(listOf(draw.copy(section = DynamicGpuData.ChunkSectionInfo(32, 0, 0, 0.5f)))))
    check(moved !== firstTable && !bytes(moved).contentEquals(firstBytes))
    sectionStaging.rotate(1L)
    val nextTable = tables(batch)
    check(nextTable !== firstTable && !firstTable.recording.isRecording && bytes(nextTable).contentEquals(firstBytes))
    sectionStaging.rotate(2L)
    val cachedTable = tables(batch)
    check(cachedTable !== nextTable && bytes(cachedTable).contentEquals(firstBytes))
    sectionStaging.close()
    sectionResidency.close()
    owner.retireAll()
    check(owner.closeHeap(vertex))

    val first = residency.prepare(context, staging, listOf(original))
    val firstHandle = first.buffer.handle()
    check(first.buffer.size() == 1024L * 1024L)
    staging.rotate(1L)
    check(residency.prepare(context, staging, listOf(original)).generation == first.generation)
    val second = residency.prepare(context, staging, listOf(addition))
    val secondHandle = second.buffer.handle()
    check(second.generation != first.generation && second.buffer.size() == 2L * 1024L * 1024L)
    check(destroys(firstHandle) == 0)
    MCDR_ABI.completedFences[context] = 1L
    MCDR_ABI.completedFences[context + 1L] = 1000L
    collect()
    check(destroys(firstHandle) == 0) { "Unsealed replacement retired on an earlier fence" }
    staging.rotate(2L)
    collect()
    check(destroys(firstHandle) == 0) { "Other context completion retired this atlas" }
    MCDR_ABI.completedFences[context] = 2L
    collect()
    check(destroys(firstHandle) == 1 && destroys(secondHandle) == 0)

    val priorOffset = second.offset(addition)
    MCDR_ABI.failCopyAt = MCDR_ABI.copyCalls + 1
    check(runCatching { residency.prepare(context, staging, listOf(overflow)) }.isFailure)
    val failed = latestAtlas()
    check(failed != secondHandle && destroys(failed) == 0)
    val retained = residency.prepare(context, staging, listOf(addition))
    check(retained.generation == second.generation && retained.buffer === second.buffer)
    check(retained.offset(addition) == priorOffset) { "Failed upload changed published offsets" }
    staging.rotate(3L)
    collect()
    check(destroys(failed) == 0) { "Failed upload retired before its submission completed" }
    MCDR_ABI.completedFences[context] = 3L
    collect()
    check(destroys(failed) == 1 && destroys(secondHandle) == 0)

    MCDR_ABI.failCopyAt = MCDR_ABI.copyCalls + 1
    check(runCatching { residency.prepare(context, staging, listOf(abandoned)) }.isFailure)
    val unsubmitted = latestAtlas()
    MCDR_ABI.completedFences[context] = 100L
    collect()
    check(destroys(unsubmitted) == 0) { "Unsubmitted resource retired without command destruction" }
    staging.close()
    check(destroys(unsubmitted) == 1 && destroys(secondHandle) == 0)
    residency.close()
    staging.close()
    residency.close()
    val copyLock = ReentrantLock()
    val originals = D3D12TerrainVertexPages(1024, 28, copyLock, reuse = D3D12TerrainVertexPages.RangeReuse.FRESH_CPU_WRITES)
    fun mesh() = object : net.minecraft.client.renderer.chunk.SectionMesh {
        override fun facesCanSeeEachother(first: net.minecraft.core.Direction, second: net.minecraft.core.Direction) = true
    }
    val firstMesh = mesh()
    val secondMesh = mesh()
    val thirdMesh = mesh()
    val expected = ByteArray(112) { (it * 13).toByte() }.also { it[29] = 91 }
    val copies = MCDR_ABI.copyCalls
    fun publish(mesh: net.minecraft.client.renderer.chunk.SectionMesh) {
        originals.upload(mesh, 112, { size -> D3D12GpuBuffer.createCpuInitializedVertexPage(size, "test indexed vertices") }) {
            (it.buffer as D3D12GpuBuffer).writeUnpublishedVertices(it.offset, java.nio.ByteBuffer.wrap(expected))
        }
    }
    publish(firstMesh)
    val lookup = java.util.concurrent.FutureTask { originals.allocation(firstMesh) }
    Thread.ofPlatform().start(lookup)
    val raw = originals.leases.requireAllocation(checkNotNull(lookup.get(5L, java.util.concurrent.TimeUnit.SECONDS)))
    val gpu = raw.buffer as D3D12GpuBuffer
    val bytes = MCDR_ABI.buffers.getValue(gpu.handle()).bytes
    check(gpu.usage() == GpuBuffer.USAGE_VERTEX or GpuBuffer.USAGE_COPY_SRC or GpuBuffer.USAGE_COPY_DST)
    check(runCatching { gpu.map(0, 1, false, true) }.isFailure)
    check(ByteArray(112).also { bytes.get(raw.offset.toInt(), it) }.contentEquals(expected))
    publish(secondMesh)
    check(copyLock.withLock { !originals.indexedBufferExposed(secondMesh) })
    check(originals.exposeIndexedBuffer(raw.allocation) === gpu)
    check(copyLock.withLock { originals.indexedBufferExposed(secondMesh) })
    val exposed = originals.leases.requireAllocation(checkNotNull(originals.allocation(secondMesh)))
    originals.retire(firstMesh)
    publish(thirdMesh)
    check(originals.buffer(checkNotNull(originals.allocation(thirdMesh))) !== gpu)
    val lease = exposed.retainRead()
    originals.close()
    check(!gpu.isClosed && MCDR_ABI.copyCalls == copies)
    lease.close()
    check(gpu.isClosed)
    println("PASS mapped indexed vertices: exact bytes, worker lookup, GPU-writable usage, zero copies and safe retirement")
    check(MCDR_ABI.buffers.values.all { it.destroys == 1 })
    println("PASS actual atlas/transient classes: growth, upload failure, publication rollback, per-context fences, unsubmitted retention, terminal cleanup")
}
