package io.github.dxegp.render.terrain.mesh

import com.mojang.renderpearl.api.buffers.GpuBuffer
import com.mojang.renderpearl.api.buffers.GpuBufferSlice
import com.mojang.blaze3d.vertex.TlsfAllocator
import net.minecraft.client.renderer.DynamicGpuData
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import net.minecraft.core.SectionPos
import io.github.dxegp.d3d12.resource.D3D12GpuBuffer
import java.util.concurrent.locks.ReentrantLock
import io.github.dxegp.d3d12.ffi.MCDR_ABI
import io.github.dxegp.d3d12.ffi.MCDR_ABI.TerrainCandidateLayout
import io.github.dxegp.d3d12.resource.D3D12TransientMemory
import io.github.dxegp.d3d12.resource.D3D12UploadRead
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.withLock

private fun geometry(generation: Long, meshlets: Int, directionMask: Int = 1) = D3D12SectionGeometry.LayerUpload(
    generation, "SOLID", meshlets * 6, meshlets * 112, meshlets * 24,
    List(meshlets) { quad -> D3D12MeshletBuilder.Meshlet(quad, 1, 0, 0, 0, 255, 255, 255, directionMask) })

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
    fun latestAtlas(): Long = MCDR_ABI.buffers.entries.last {
        it.value.usage == (GpuBuffer.USAGE_COPY_SRC or GpuBuffer.USAGE_COPY_DST or D3D12GpuBuffer.USAGE_TERRAIN_RAW_SRV)
    }.key
    fun destroys(handle: Long): Int = MCDR_ABI.buffers.getValue(handle).destroys

    D3D12GpuBuffer(GpuBuffer.USAGE_MAP_WRITE, 128L, "upload ranges").use { buffer ->
        val first = buffer.registerUploadAllocation(0L, 64L)
        val second = buffer.registerUploadAllocation(64L, 64L)
        val mapping = buffer.map(0L, 64L, false, true)
        mapping.data().putLong(0L)
        check(first.readRange(0L, 8L) == D3D12UploadRead.Unavailable(D3D12UploadRead.Reason.WRITE_OPEN))
        buffer.retireUploadAllocation(first)
        check(!first.canReuseRange)
        val replacement = buffer.registerUploadAllocation(0L, 64L)
        mapping.close()
        check(first.canReuseRange && replacement.readRange(0L, 8L) is D3D12UploadRead.Available)
        buffer.map(60L, 8L, false, true).use { it.data().putLong(1L) }
        check(replacement.readRange(60L, 4L) is D3D12UploadRead.Available)
        check(second.readRange(64L, 4L) is D3D12UploadRead.Available)
        check(second.readRange(64L, 8L) == D3D12UploadRead.Unavailable(D3D12UploadRead.Reason.WRITE_RANGE_UNAVAILABLE))
    }
    println("PASS upload mappings: exact range, replacement during write and partial overlap")

    val camera = ByteArray(64)
    val recording = staging.currentUploadRecording
    D3D12GpuBuffer(GpuBuffer.USAGE_UNIFORM or GpuBuffer.USAGE_COPY_DST, 64L).use { uniform ->
        val payload = ByteBuffer.allocate(80).position(16)
        payload.putInt(76, 1234)
        uniform.recordUniformUpload(recording, payload)
        check(uniform.copyUniformPrefix(uniform.slice(), recording, camera, 0, 64))
        check(payload.position() == 16 && ByteBuffer.wrap(camera).getInt(60) == 1234)
        check(!uniform.copyUniformPrefix(uniform.slice(0, 48), recording, camera, 0, 64))
        val other = io.github.dxegp.d3d12.resource.D3D12UploadRecording(context)
        check(!uniform.copyUniformPrefix(uniform.slice(), other, camera, 0, 64))
        uniform.recordWrite()
        check(!uniform.copyUniformPrefix(uniform.slice(), recording, camera, 0, 64))
    }
    D3D12GpuBuffer(GpuBuffer.USAGE_UNIFORM or GpuBuffer.USAGE_MAP_WRITE, 512L).use { uniform ->
        val slice = uniform.slice(256, 256)
        uniform.map(256L, 256L, false, true).use { mapped ->
            mapped.data().putInt(60, 5678)
            check(!uniform.copyUniformPrefix(slice, recording, camera, 0, 64))
        }
        check(uniform.copyUniformPrefix(slice, recording, camera, 0, 64))
        check(ByteBuffer.wrap(camera).order(ByteOrder.LITTLE_ENDIAN).getInt(60) == 5678)
        check(!uniform.copyUniformPrefix(uniform.slice(0, 256), recording, camera, 0, 64))
    }
    println("PASS camera uniforms: payload, recording, overwrite, mapped ranges and open writes")

    var opens = 0
    val sectionStaging = D3D12TransientMemory(context + 1, Runnable { opens++ })
    val inputs = sectionStaging.beginTerrainInputs()
    repeat(9) { page -> sectionStaging.writeTerrainInput(inputs, 4L) { it.putInt(page) } }
    check(opens == 1)
    val sectionResidency = D3D12MeshletResidency()
    val vertex = D3D12GpuBuffer(GpuBuffer.USAGE_VERTEX, 256L, "terrain vertices")
    val allocator = TlsfAllocator(TlsfAllocator.Heap(256))
    val owner = TerrainGeometryAllocations(ReentrantLock())
    val allocation = checkNotNull(owner.reserveUpload(allocator, checkNotNull(allocator.allocate(112, 20)), vertex, 112))
    val draw = D3D12MeshDrawCapture.DrawSnapshot(0, DynamicGpuData.ChunkSectionInfo(16, 0, 0, 1f), addition, allocation)
    val batch = D3D12MeshDrawCapture.Batch(listOf(draw))
    fun tables(selection: D3D12MeshDrawCapture.Batch, layout: TerrainCandidateLayout = TerrainCandidateLayout.Regions) =
        checkNotNull(selection.prepareTables("SOLID", vertex, 0L, sectionStaging.beginTerrainInputs(),
            sectionStaging, sectionResidency, layout))
    val firstTable = tables(batch)
    fun sliceBytes(slice: GpuBufferSlice): ByteArray {
        val buffer = MCDR_ABI.buffers.getValue((slice.buffer() as D3D12GpuBuffer).handle()).bytes
        return ByteArray(slice.length().toInt()).also { buffer.get(slice.offset().toInt(), it) }
    }
    fun bytes(table: D3D12MeshDrawCapture.BatchTables): ByteArray = sliceBytes(table.sections)
    val firstBytes = bytes(firstTable)
    check(tables(batch) === firstTable)
    val moved = tables(D3D12MeshDrawCapture.Batch(listOf(draw.copy(section = DynamicGpuData.ChunkSectionInfo(32, 0, 0, 0.5f)))))
    check(moved !== firstTable && !bytes(moved).contentEquals(firstBytes))
    sectionStaging.rotate(1L)
    check(runCatching { sectionStaging.writeTerrainInput(inputs, 4L) { it.putInt(0) } }
        .exceptionOrNull() is IllegalStateException)
    println("PASS terrain inputs: nine slices share one open and reject a sealed recording")
    val nextTable = tables(batch)
    check(nextTable !== firstTable && !firstTable.recording.isRecording && bytes(nextTable).contentEquals(firstBytes))
    sectionStaging.rotate(2L)
    val cachedTable = tables(batch)
    check(cachedTable !== nextTable && bytes(cachedTable).contentEquals(firstBytes))

    val unbounded = geometry(5L, 1, D3D12MeshletBuilder.BOUNDS_OUTSIDE_SECTION)
    val draws = List(129) { index ->
        draw.copy(section = DynamicGpuData.ChunkSectionInfo(index * 16 - 1024, -64, 128 - index * 16, 1f),
            geometry = if (index == 127) unbounded else addition)
    }
    val grouped = D3D12MeshDrawCapture.Batch(draws)
    val groupedTable = tables(grouped)
    val groupedBytes = bytes(groupedTable)
    val sectionBytes = draws.size * 40
    check(groupedTable.sectionCount == draws.size && groupedBytes.size == sectionBytes + 3 * 32)
    val rows = ByteBuffer.wrap(groupedBytes).order(ByteOrder.LITTLE_ENDIAN)
    for (index in draws.indices) {
        check(rows.getInt(index * 40 + 32) == index) { "Region rows changed section order at $index" }
    }
    val regions = rows.slice(sectionBytes, 3 * 32).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
    val expectedRegions = intArrayOf(-1024, -64, -880, 1, -16, -64, 128, 0)
    check(expectedRegions.indices.all { regions.get(it) == expectedRegions[it] }) { "Incorrect signed region bounds" }
    check((8 until 24).all { regions.get(it) == 0 }) { "The unbounded region and the short tail must pass through" }
    check(bytes(tables(grouped, TerrainCandidateLayout.Sections)).contentEquals(groupedBytes.copyOf(sectionBytes)))
    check(bytes(tables(grouped)).contentEquals(groupedBytes))
    val shortestBounded = bytes(tables(D3D12MeshDrawCapture.Batch(draws.take(16))))
    check(ByteBuffer.wrap(shortestBounded).order(ByteOrder.LITTLE_ENDIAN).getInt(16 * 40 + 12) == 1)
    sectionStaging.rotate(3L)
    check(!groupedTable.recording.isRecording && bytes(tables(grouped)).contentEquals(groupedBytes))
    println("PASS terrain candidate uploads: signed bounds, short and unbounded regions, layout and recording reuse")

    val residentPage = D3D12TerrainRegionPage(ChunkSectionLayer.SOLID)
    val residentVertices = D3D12GpuBuffer(GpuBuffer.USAGE_VERTEX, 4096L, "resident test vertices")
    val residentAllocator = TlsfAllocator(TlsfAllocator.Heap(residentVertices.size()))
    val residentAllocations = List(3) {
        val range = checkNotNull(residentAllocator.allocate(112, 20))
        checkNotNull(owner.reserveUpload(residentAllocator, range, residentVertices, 112, residentPage))
    }
    residentPage.publish(SectionPos.asLong(-2, 0, 0), addition, residentAllocations[0])
    residentPage.publish(SectionPos.asLong(-4, 0, 0), addition, residentAllocations[1])
    residentPage.publish(SectionPos.asLong(4, 0, 1), unbounded, residentAllocations[2])
    val fullLayout = checkNotNull(residentPage.snapshot())
    check(fullLayout.geometries.size == 2 && fullLayout.meshletCount == 3L)
    residentPage.retire(residentAllocations[1])
    val withoutDuplicate = checkNotNull(residentPage.snapshot())
    check(withoutDuplicate.geometries === fullLayout.geometries && withoutDuplicate.meshletCount == 2L)
    check(fullLayout.draws.size == 3 && withoutDuplicate.draws.size == 2)
    residentPage.publish(SectionPos.asLong(-4, 0, 0), addition, residentAllocations[1])
    check(checkNotNull(residentPage.snapshot()).geometries === fullLayout.geometries)
    val selectedRows = LongArray(residentAllocations.size)
    fun residentTables(vararg visible: Pair<Int, Float>,
        extraction: D3D12MeshDrawCapture.ResidentExtraction = D3D12MeshDrawCapture.ResidentExtraction()
    ): D3D12MeshDrawCapture.BatchTables {
        D3D12MeshDrawCapture.beginExtraction()
        try {
            for ([index, fade] in visible) {
                selectedRows[index] = extraction.select(residentAllocations[index], fade, residentPage)
                check(selectedRows[index] >= 0)
            }
        } finally {
            D3D12MeshDrawCapture.finishExtraction()
        }
        val selected = extraction.batches().getValue(ChunkSectionLayer.SOLID).single()
        check(selected.drawCount == visible.size)
        return checkNotNull(selected.prepareTables("SOLID", residentVertices, 0L, sectionStaging.beginTerrainInputs(),
            sectionStaging, sectionResidency, TerrainCandidateLayout.ResidentRegions))
    }
    val stable = D3D12MeshDrawCapture.ResidentExtraction()
    val resident = residentTables(2 to 0.25f, 0 to 0.75f, extraction = stable)
    val residentBytes = bytes(resident)
    check(resident.sectionCount == 3 && resident.meshletCount == 2 && residentBytes.size == 3 * 40 + 2 * 32)
    val residentBounds = ByteBuffer.wrap(residentBytes, 3 * 40, 2 * 32).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
    val expectedBounds = intArrayOf(-64, 0, 0, 0, -32, 0, 0, Int.MIN_VALUE or 2, 64, 0, 16, 2, 64, 0, 16, 1)
    check(expectedBounds.indices.all { residentBounds.get(it) == expectedBounds[it] })
    val originalMembers = sliceBytes(checkNotNull(resident.membership))
    val members = ByteBuffer.wrap(originalMembers).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
    val expectedMembers = intArrayOf(1, 0, 0, 1, 0, 1, 0.75f.toRawBits(), 0.25f.toRawBits())
    check(members.remaining() == expectedMembers.size && expectedMembers.indices.all { members.get(it) == expectedMembers[it] })
    sectionStaging.rotate(4L)
    D3D12MeshDrawCapture.beginExtraction()
    check(stable.reuse())
    D3D12MeshDrawCapture.finishExtraction()
    val stableBatch = stable.batches().getValue(ChunkSectionLayer.SOLID).single()
    val reused = checkNotNull(stableBatch.prepareTables("SOLID", residentVertices, 0L, sectionStaging.beginTerrainInputs(),
        sectionStaging, sectionResidency, TerrainCandidateLayout.ResidentRegions))
    check(reused.recording !== resident.recording && reused.sections === resident.sections)
    val oldMembers = checkNotNull(resident.membership)
    val newMembers = checkNotNull(reused.membership)
    check(oldMembers.buffer() !== newMembers.buffer() || oldMembers.offset() != newMembers.offset())
    check(sliceBytes(oldMembers).contentEquals(sliceBytes(newMembers)))
    D3D12MeshDrawCapture.beginExtraction()
    val fading = checkNotNull(stable.copyMembership())
    fading.writeFade(selectedRows[0], 0.5f)
    val fadedBatch = fading.batches().getValue(ChunkSectionLayer.SOLID).single()
    D3D12MeshDrawCapture.finishExtraction()
    val faded = checkNotNull(fadedBatch.prepareTables("SOLID", residentVertices, 0L, sectionStaging.beginTerrainInputs(),
        sectionStaging, sectionResidency, TerrainCandidateLayout.ResidentRegions))
    val fadedMembers = ByteBuffer.wrap(sliceBytes(checkNotNull(faded.membership))).order(ByteOrder.LITTLE_ENDIAN)
    check(faded.sections === resident.sections && faded.meshletCount == resident.meshletCount)
    check(fadedMembers.getFloat(24) == 0.5f && fadedMembers.getFloat(28) == 1f)
    check(sliceBytes(oldMembers).contentEquals(originalMembers) && sliceBytes(newMembers).contentEquals(originalMembers))
    val movedResident = residentTables(1 to 0.5f)
    check(movedResident.sections.buffer() === resident.sections.buffer() && bytes(movedResident).contentEquals(residentBytes))
    val movedMembers = ByteBuffer.wrap(sliceBytes(checkNotNull(movedResident.membership))).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
    val expectedMovedMembers = intArrayOf(2, 0, 0, 0, 0, 1, 0.5f.toRawBits())
    check(movedMembers.remaining() == expectedMovedMembers.size &&
        expectedMovedMembers.indices.all { movedMembers.get(it) == expectedMovedMembers[it] })
    sectionStaging.rotate(5L)
    residentPage.retire(residentAllocations[2])
    val incomplete = sectionResidency.prepare(context + 1L, sectionStaging, emptyList())
    val writeFailure = runCatching {
        residentPage.candidates(checkNotNull(residentPage.snapshot()), incomplete, sectionStaging,
            sectionStaging.beginTerrainInputs())
    }.exceptionOrNull()
    check(writeFailure?.message == "Terrain geometry missing from descriptor batch")
    val changedResident = residentTables(1 to 0.5f)
    val previousCandidateHandle = (resident.sections.buffer() as D3D12GpuBuffer).handle()
    check(changedResident.sectionCount == 2 && changedResident.sections.buffer() === resident.sections.buffer()) {
        "Rebuilding a candidate table should append to the existing upload buffer"
    }
    check(changedResident.sections.offset() % 256L == 0L &&
        changedResident.sections.offset() >= resident.sections.offset() + resident.sections.length())
    check(changedResident.sections.length() == 2 * 40L + 32L && bytes(resident).contentEquals(residentBytes))
    check(sectionStaging.retainPreparedUploadRead(resident.sections) is D3D12UploadRead.Unavailable)
    sectionStaging.rotate(6L)
    residentPage.publish(SectionPos.asLong(4, 0, 1), unbounded, residentAllocations[2])
    check(residentTables(1 to 0.5f).sections.buffer() === resident.sections.buffer())
    sectionStaging.rotate(7L)
    residentPage.retire(residentAllocations[2])
    check(residentTables(1 to 0.5f).sections.buffer() === resident.sections.buffer())
    sectionStaging.rotate(8L)
    residentPage.publish(SectionPos.asLong(4, 0, 1), unbounded, residentAllocations[2])
    val replacement = residentTables(1 to 0.5f)
    check(replacement.sections.buffer() !== resident.sections.buffer())
    check(bytes(resident).contentEquals(residentBytes))
    MCDR_ABI.completedFences[context + 1L] = 7L
    sectionStaging.allocateStaging(4L, 4L, GpuBuffer.USAGE_COPY_SRC, 0L, 1L).close()
    check(destroys(previousCandidateHandle) == 0)
    MCDR_ABI.completedFences[context + 1L] = 8L
    sectionStaging.allocateStaging(4L, 4L, GpuBuffer.USAGE_COPY_SRC, 0L, 1L).close()
    check(destroys(previousCandidateHandle) == 1)

    val other = D3D12TransientMemory(context + 2L, Runnable {})
    val pinned = other.retainPreparedUploadRead(replacement.sections) as D3D12UploadRead.Available
    other.rotate(1L)
    sectionStaging.rotate(9L)
    MCDR_ABI.completedFences[context + 1L] = 9L
    sectionStaging.allocateStaging(4L, 4L, GpuBuffer.USAGE_COPY_SRC, 0L, 1L).close()
    residentPage.retire(residentAllocations[2])
    val shortened = residentTables(1 to 0.5f)
    check(shortened.sections.offset() != replacement.sections.offset())
    residentPage.publish(SectionPos.asLong(4, 0, 1), unbounded, residentAllocations[2])
    val pinnedElsewhere = residentTables(1 to 0.5f)
    check(pinnedElsewhere.sections.offset() != replacement.sections.offset())
    check(bytes(replacement).contentEquals(residentBytes))
    MCDR_ABI.completedFences[context + 2L] = 1L
    other.allocateStaging(4L, 4L, GpuBuffer.USAGE_COPY_SRC, 0L, 1L).close()
    other.close()
    residentPage.retire(residentAllocations[2])
    val recycled = residentTables(1 to 0.5f)
    check(recycled.sections.buffer() === replacement.sections.buffer())
    check(recycled.sections.offset() == replacement.sections.offset())
    val fresh = sectionStaging.retainPreparedUploadRead(recycled.sections) as D3D12UploadRead.Available
    check(fresh.ownerIdentity != pinned.ownerIdentity && !pinned.isCurrent(context + 2L))
    check(bytes(recycled).contentEquals(bytes(shortened)) && bytes(pinnedElsewhere).contentEquals(residentBytes))
    val reset = residentTables(0 to 1f, 1 to 0.125f)
    val resetMembers = ByteBuffer.wrap(sliceBytes(checkNotNull(reset.membership))).order(ByteOrder.LITTLE_ENDIAN)
    check(resetMembers.getFloat(12) == 1f && resetMembers.getFloat(16) == 0.125f)
    residentPage.publish(SectionPos.asLong(4, 0, 1), unbounded, residentAllocations[2])
    val beforeShift = residentTables(2 to 1f)
    val initialRows = bytes(beforeShift)
    residentPage.retire(residentAllocations[0])
    val afterShift = residentTables(2 to 1f)
    val shifted = ByteBuffer.wrap(bytes(afterShift)).order(ByteOrder.LITTLE_ENDIAN)
    check(shifted.getInt(40 + 32) == 1 && shifted.getInt(40 + 36) == 0)
    check(shifted.array().copyOfRange(40, 72).contentEquals(initialRows.copyOfRange(80, 112)))
    check(bytes(beforeShift).contentEquals(initialRows))
    residentPage.close()
    D3D12MeshDrawCapture.clearExtractionReads()
    check(owner.closeHeap(residentVertices))
    println("PASS resident terrain candidates: spatial bounds, cross-context slot reuse, failed writes and fence retirement")

    sectionStaging.close()
    sectionResidency.close()
    owner.retireAll()
    check(owner.closeHeap(vertex))

    val meshlets = mutableListOf(
        D3D12MeshletBuilder.Meshlet(0, 16, 1, 2, 3, 4, 5, 6, 64),
        D3D12MeshletBuilder.Meshlet(16, 3, 7, 8, 9, 10, 11, 12, 129))
    val packedLayer = D3D12SectionGeometry.LayerUpload(11, "SOLID", 19 * 6, 19 * 80, 0, meshlets)
    val expectedLayout = meshlets.toList()
    meshlets.clear()
    check(packedLayer.meshlets == expectedLayout && !packedLayer.bounded && packedLayer.maximumMeshletQuads == 16)
    val packedBytes = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN)
    repeat(2) { packedLayer.descriptors.writeTo(packedBytes) }
    val expectedWords = intArrayOf(0x10030201, 0x40060504, 0, 0, 0x03090807, 0x810c0b0a.toInt(), 64, 0)
    check(packedBytes.position() == 64 && (0 until 16).all { packedBytes.getInt(it * 4) == expectedWords[it % 8] })

    val initialSelection = D3D12MeshletResidency.Selection(setOf(original))
    val first = residency.prepare(context, staging, initialSelection)
    val firstHandle = first.buffer.handle()
    check(first.buffer.size() == 1024L * 1024L)
    staging.rotate(1L)
    check(residency.prepare(context, staging, listOf(original)).generation == first.generation)
    val beforeGrowth = MCDR_ABI.copyCalls
    val second = residency.prepare(context, staging, listOf(addition))
    check(MCDR_ABI.copyCalls == beforeGrowth + 2)
    val rebound = residency.prepare(context, staging, initialSelection, first)
    check(rebound.generation == second.generation && rebound.buffer === second.buffer)
    check(first.offsetEpoch == rebound.offsetEpoch && rebound.offset(original) == first.offset(original))
    check(residency.prepare(context, staging, initialSelection, rebound) === rebound)
    check(MCDR_ABI.copyCalls == beforeGrowth + 2)
    val secondHandle = second.buffer.handle()
    val oldPrefix = MCDR_ABI.buffers.getValue(firstHandle).bytes
    check(MCDR_ABI.buffers.getValue(secondHandle).bytes.slice(0, oldPrefix.capacity()) == oldPrefix)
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
    check(first.offset(original) == 0 && first.range(addition) == null && second.range(original) == null)
    val isolatedStaging = D3D12TransientMemory(context + 3L, Runnable {})
    try {
        D3D12MeshletResidency().use { isolatedResidency ->
            val copies = MCDR_ABI.copyCalls
            val other = isolatedResidency.prepare(context + 3L, isolatedStaging, listOf(addition, addition))
            check(other.generation != second.generation && other.offset(addition) == 0)
            check(second.residentOffset(addition) == priorOffset)
            val mixed = D3D12MeshletResidency.Selection(linkedSetOf(addition, original))
            val combined = residency.prepare(context, staging, mixed, second)
            check(combined.offset(original) == 0 && combined.offset(addition) == priorOffset)
            check(residency.prepare(context, staging, mixed, combined) === combined)
            check(MCDR_ABI.copyCalls == copies + 1)
            val afterOther = residency.prepare(context, staging, listOf(addition))
            check(afterOther.generation == second.generation && afterOther.offset(addition) == priorOffset)
            check(MCDR_ABI.copyCalls == copies + 1)
        }
    } finally {
        isolatedStaging.close()
    }

    val retryable = geometry(6L, 1)
    val beforeAppend = MCDR_ABI.copyCalls
    MCDR_ABI.failCopyAt = beforeAppend + 1
    check(runCatching { residency.prepare(context, staging, listOf(retryable, retryable)) }.isFailure)
    check(second.range(retryable) == null)
    val retried = residency.prepare(context, staging, listOf(retryable, retryable))
    check(retried.generation == second.generation && retried.range(retryable)?.descriptorCount == 1)
    check(retried.offset(retryable) == original.meshlets.size + addition.meshlets.size)
    check(MCDR_ABI.copyCalls == beforeAppend + 2)
    MCDR_ABI.failCopyAt = MCDR_ABI.copyCalls + 2
    check(runCatching { residency.prepare(context, staging, listOf(overflow)) }.isFailure)
    val failed = latestAtlas()
    check(failed != secondHandle && destroys(failed) == 0)
    check(overflow.descriptorLocation == null && residency.prepare(context, staging, initialSelection, rebound) === rebound)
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
    fun publish(mesh: net.minecraft.client.renderer.chunk.SectionMesh) = copyLock.withLock {
        val reserved = originals.reserve(112) { size ->
            D3D12GpuBuffer.createCpuInitializedVertexPage(size, "test indexed vertices")
        }
        val allocation = reserved.allocation
        (allocation.buffer as D3D12GpuBuffer).writeUnpublishedVertices(allocation.offset, java.nio.ByteBuffer.wrap(expected))
        originals.publish(mesh, reserved)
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
