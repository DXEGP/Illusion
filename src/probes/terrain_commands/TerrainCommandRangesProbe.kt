package io.github.dxegp.render.terrain.mesh

import com.mojang.blaze3d.vertex.ByteBufferBuilder
import com.mojang.blaze3d.vertex.MeshData
import com.mojang.blaze3d.vertex.TlsfAllocator
import com.mojang.renderpearl.api.pipeline.IndexType
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import org.lwjgl.system.MemoryUtil
import com.mojang.renderpearl.api.buffers.GpuBuffer
import io.github.dxegp.d3d12.resource.D3D12GpuBuffer
import net.minecraft.client.renderer.DynamicGpuData
import net.minecraft.client.renderer.chunk.SectionMesh
import net.minecraft.client.renderer.chunk.VisGraph
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import java.util.BitSet
import net.minecraft.core.Direction
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

fun main() {
    val visibility = D3D12SectionVisibility.workers.get()
    val random = kotlin.random.Random(5082)
    val position = BlockPos.MutableBlockPos()
    repeat(320) { sample ->
        val vanilla = VisGraph()
        val blocked = BitSet(4096)
        val density = random.nextInt(4097)
        for (cell in 0 until 4096) {
            val x = cell and 15
            val y = cell ushr 8
            val z = (cell ushr 4) and 15
            val opaque = when (sample) {
                0 -> false
                1 -> true
                2 -> x == 7 && cell != 7
                3 -> x == 7
                4 -> y == 7
                5 -> z == 7
                6 -> x != 8 || y != 8
                7 -> (x + y + z) and 1 == 0
                else -> random.nextInt(4096) < density
            }
            if (opaque) {
                blocked.set(cell)
                vanilla.setOpaque(position.set(x - 32, y - 64, z + 48))
            }
        }
        val expected = vanilla.resolve()
        val actual = visibility.resolve(blocked, 4096 - blocked.cardinality())
        for (from in Direction.entries) for (to in Direction.entries) {
            check(expected.visibilityBetween(from, to) == actual.visibilityBetween(from, to)) {
                "Section visibility differs at $sample, $from to $to"
            }
        }
    }
    println("PASS section visibility: walls, threshold, tunnels, random cells and boundary directions")

    fun buildSection(quadCount: Int): D3D12SectionGeometry {
        val layer = ChunkSectionLayer.SOLID
        val byteCount = 4 * quadCount * layer.vertexFormat().vertexSize
        return ByteBufferBuilder(byteCount).use { buffer ->
            MemoryUtil.memSet(buffer.reserve(byteCount), 0, byteCount.toLong())
            val draw = MeshData.DrawState(layer.vertexFormat(), 4 * quadCount, 6 * quadCount,
                PrimitiveTopology.QUADS, IndexType.SHORT)
            MeshData(checkNotNull(buffer.build()), draw).use { mesh ->
                D3D12SectionGeometry(mapOf(layer to mesh), 16)
            }
        }
    }
    val oldSection = buildSection(17)
    val retained = checkNotNull(oldSection.snapshot("SOLID"))
    val edited = checkNotNull(buildSection(1).snapshot("SOLID"))
    oldSection.retire()
    check(oldSection.snapshot("SOLID") == null && retained.generation != edited.generation)
    check(retained.meshlets.map { it.quadCount } == listOf(16, 1) && edited.quadCount == 1)
    val pages = List(2) { D3D12GpuBuffer(GpuBuffer.USAGE_VERTEX, 4096) }
    val allocators = List(2) { TlsfAllocator(TlsfAllocator.Heap(4096)) }
    val owner = TerrainGeometryAllocations(ReentrantLock())
    val extraction = D3D12MeshDrawCapture.Extraction()
    val layers = listOf(ChunkSectionLayer.SOLID, ChunkSectionLayer.CUTOUT)
    D3D12MeshDrawCapture.clearExtractionReads()
    D3D12MeshDrawCapture.beginExtraction()
    check(runCatching { D3D12MeshDrawCapture.beginExtraction() }.isFailure)
    val allocations = List(5) { index ->
        val layer = layers[if (index == 4) 1 else 0]
        val page = if (index == 1) 1 else 0
        val allocator = allocators[page]
        val allocation = checkNotNull(allocator.allocate(80, 20))
        val read = checkNotNull(owner.reserveUpload(allocator, allocation, pages[page], 80))
        val geometry = D3D12SectionGeometry.LayerUpload(index + 1L, layer.name, 6, 80, 0,
            listOf(D3D12MeshletBuilder.Meshlet(0, 1, 0, 0, 0, 255, 255, 255, 1)))
        extraction.add(layer, index * 16, 0, 0, 1f, geometry, read)
        allocation
    }
    val batches = extraction.batches()
    val solid = batches.getValue(ChunkSectionLayer.SOLID)
    val cutout = batches.getValue(ChunkSectionLayer.CUTOUT)
    check(batches.keys == layers.toSet() && solid.size == 2 && cutout.size == 1)
    for ((batch, expected) in listOf(solid[0] to listOf(0, 2, 3), solid[1] to listOf(1), cutout[0] to listOf(4))) {
        check(batch.vertexBuffer === pages[if (expected == listOf(1)) 1 else 0])
        check(batch.drawCount == expected.size)
        check(batch.terrainDrawFacts.map { it.sectionX } == expected.map { it * 16 })
        check(batch.terrainDrawFacts.map { it.geometryGeneration } == expected.map { it + 1L })
        check(batch.terrainDrawFacts.map { it.primitiveBase } == expected.indices.map { it * 2 })
        check(batch.commandSelections.map { it.baseInstance } == expected.indices.toList())
    }
    val regions = D3D12TerrainRegionPage(ChunkSectionLayer.SOLID)
    val negative = SectionPos.asLong(-1, -1, -1)
    val neighbor = SectionPos.asLong(-4, -1, -1)
    val other = SectionPos.asLong(0, -1, -1)
    val residentDraws = solid[0].draws
    for ([node, draw] in listOf(negative, other, neighbor).zip(residentDraws)) {
        regions.publish(node, draw.geometry, draw.vertexAllocation)
    }
    val beforeEdit = checkNotNull(regions.snapshot())
    check(regions.snapshot() === beforeEdit)
    check(beforeEdit.bounds.map { it.minX to it.maxX } == listOf(-64 to -16, 0 to 0))
    val residentFrame = D3D12MeshDrawCapture.ResidentExtraction()
    check(residentFrame.add(regions, residentDraws[0].vertexAllocation, 0.25f))
    check(residentFrame.add(regions, residentDraws[0].vertexAllocation, 0.25f))
    check(residentFrame.batches().getValue(ChunkSectionLayer.SOLID).single().drawCount == 1)
    check(residentFrame.hasCurrentLayouts())
    regions.retire(residentDraws[0].vertexAllocation)
    check(!residentFrame.hasCurrentLayouts())
    val afterEdit = checkNotNull(regions.snapshot())
    check(!residentFrame.hasCurrentLayouts())
    check(afterEdit !== beforeEdit && beforeEdit.draws.size == 3 && afterEdit.draws.size == 2)
    check(!D3D12MeshDrawCapture.ResidentExtraction().add(regions, residentDraws[0].vertexAllocation, 1f))
    regions.close()
    println("PASS resident regions: signed coordinates, membership, frozen rows and retirement")
    val repeated = D3D12MeshDrawCapture.Extraction(batches)
    val modified = D3D12MeshDrawCapture.Extraction(batches)
    for (draw in solid[0].draws) {
        repeated.add(ChunkSectionLayer.SOLID, draw.section.x(), draw.section.y(), draw.section.z(),
            draw.section.visibility(), draw.geometry, draw.vertexAllocation)
        val section = if (draw === solid[0].draws.last())
            DynamicGpuData.ChunkSectionInfo(draw.section.x(), draw.section.y(), draw.section.z(), 0.5f) else draw.section
        modified.add(ChunkSectionLayer.SOLID, section.x(), section.y(), section.z(), section.visibility(),
            draw.geometry, draw.vertexAllocation)
    }
    check(repeated.batches().getValue(ChunkSectionLayer.SOLID).single() === solid[0])
    val changed = modified.batches().getValue(ChunkSectionLayer.SOLID).single()
    check(changed !== solid[0] && changed.draws.last().section.visibility() == 0.5f)
    D3D12MeshDrawCapture.finishExtraction()
    owner.retireAll()
    check(allocations.none { it.isFreed })
    check(pages.all(owner::closeHeap) && pages.none { it.isClosed })
    D3D12MeshDrawCapture.beginExtraction()
    D3D12MeshDrawCapture.retainExtractionReads(solid[0].draws.map { it.vertexAllocation })
    D3D12MeshDrawCapture.finishExtraction()
    check(allocations.map { it.isFreed } == listOf(false, true, false, false, true))
    check(pages[1].isClosed && !pages[0].isClosed)
    D3D12MeshDrawCapture.beginExtraction()
    val captured = solid[0].draws.first().vertexAllocation
    D3D12MeshDrawCapture.retainExtractionReads(listOf(captured, captured))
    D3D12MeshDrawCapture.clearExtractionReads()
    D3D12MeshDrawCapture.finishExtraction()
    check(allocations.all { it.isFreed } && pages.all { it.isClosed })
    println("PASS terrain batches: per-layer and per-buffer ordering, section and primitive facts, frame leases")

    val selectionOwner = TerrainGeometryAllocations(ReentrantLock())
    val selectionBuffer = D3D12GpuBuffer(GpuBuffer.USAGE_VERTEX, 4096)
    val selectionAllocator = TlsfAllocator(TlsfAllocator.Heap(selectionBuffer.size()))
    val selectionPage = D3D12TerrainRegionPage(ChunkSectionLayer.SOLID)
    val ranges = List(2) { index ->
        val range = checkNotNull(selectionAllocator.allocate(80, 20))
        val fact = checkNotNull(selectionOwner.reserveUpload(selectionAllocator, range, selectionBuffer, 80))
        selectionPage.publish(SectionPos.asLong(index, 0, 0), residentDraws[index].geometry, fact)
        fact
    }
    val firstSelection = D3D12MeshDrawCapture.ResidentExtraction()
    D3D12MeshDrawCapture.beginExtraction()
    check(firstSelection.add(selectionPage, ranges[0], 1f))
    val frozen = firstSelection.batches()
    val solidPages = frozen.getValue(ChunkSectionLayer.SOLID)
    check(D3D12MeshDrawCapture.solidSelection(solidPages) === firstSelection)
    check(D3D12MeshDrawCapture.solidSelection(solidPages.subList(0, solidPages.size)) == null)
    D3D12MeshDrawCapture.finishExtraction()
    val submissions = List(3) {
        D3D12MeshDrawCapture.beginExtraction()
        check(firstSelection.reuse() && firstSelection.batches() === frozen)
        D3D12MeshDrawCapture.finishExtraction()
        firstSelection.retainSubmission()
    }
    val fadedSelection = D3D12MeshDrawCapture.ResidentExtraction(firstSelection)
    D3D12MeshDrawCapture.beginExtraction()
    check(fadedSelection.add(selectionPage, ranges[0], 0.25f))
    val faded = fadedSelection.batches()
    check(D3D12MeshDrawCapture.solidSelection(faded.getValue(ChunkSectionLayer.SOLID))?.id != firstSelection.id)
    check(faded !== frozen && faded.getValue(ChunkSectionLayer.SOLID).single().drawCount == 1)
    D3D12MeshDrawCapture.finishExtraction()
    val fadeSubmission = fadedSelection.retainSubmission()
    val nextSelection = D3D12MeshDrawCapture.ResidentExtraction(fadedSelection)
    D3D12MeshDrawCapture.beginExtraction()
    check(nextSelection.add(selectionPage, ranges[1], 0.5f))
    check(nextSelection.batches() !== frozen)
    D3D12MeshDrawCapture.finishExtraction()
    selectionOwner.retireAll()
    check(selectionOwner.closeHeap(selectionBuffer) && !selectionBuffer.isClosed)
    D3D12MeshDrawCapture.beginExtraction()
    check(!firstSelection.reuse() && nextSelection.reuse())
    D3D12MeshDrawCapture.clearExtractionReads()
    D3D12MeshDrawCapture.finishExtraction()
    check(ranges[1].allocation.isFreed && !ranges[0].allocation.isFreed)
    check(runCatching { nextSelection.retainSubmission() }.isFailure)
    submissions[2].close()
    submissions[2].close()
    submissions[0].close()
    check(!ranges[0].allocation.isFreed && !selectionBuffer.isClosed)
    submissions[1].close()
    check(!ranges[0].allocation.isFreed && !selectionBuffer.isClosed)
    check(runCatching { firstSelection.retainSubmission() }.isFailure)
    fadeSubmission.close()
    check(ranges[0].allocation.isFreed && selectionBuffer.isClosed)
    selectionPage.close()
    println("PASS resident selection: frame reuse, changed fades, replacement and out-of-order retirement")

    val splitPage = D3D12TerrainRegionPage(ChunkSectionLayer.SOLID)
    val splitBuffer = D3D12GpuBuffer(GpuBuffer.USAGE_VERTEX, 16 * 1024L)
    val splitAllocator = TlsfAllocator(TlsfAllocator.Heap(splitBuffer.size()))
    val splitOwner = TerrainGeometryAllocations(ReentrantLock())
    val splitRanges = List(67) { index ->
        val range = checkNotNull(splitAllocator.allocate(80, 20))
        val vertex = checkNotNull(splitOwner.reserveUpload(splitAllocator, range, splitBuffer, 80, splitPage))
        val node = when (index) {
            0 -> negative
            66 -> SectionPos.asLong(4, 0, 0)
            else -> SectionPos.asLong(index % 4, 0, 0)
        }
        splitPage.publish(node, edited, vertex)
        vertex
    }
    val split = checkNotNull(splitPage.snapshot())
    check(split.firstRows.contentEquals(intArrayOf(0, 1, 65, 66)))
    check(split.bounds.map { it.count } == listOf(1, 64, 1, 1))
    check(runCatching { splitPage.publish(negative, edited, splitRanges[65]) }.isFailure)
    check(splitPage.snapshot() === split)
    splitPage.retire(splitRanges[0])
    val shifted = checkNotNull(splitPage.snapshot())
    check(shifted.firstRows.contentEquals(intArrayOf(0, 64, 65)))
    check(shifted.bounds.indices.all { shifted.bounds[it] === split.bounds[it + 1] })
    check(splitRanges[0].residentRow == -1 && splitRanges[0].residentRegion == -1)
    check(splitRanges[65].residentRow == 64 && splitRanges[65].residentRegion == 1)
    val shiftedSelection = D3D12MeshDrawCapture.ResidentExtraction()
    D3D12MeshDrawCapture.beginExtraction()
    for (index in 64..66) check(shiftedSelection.add(splitRanges[index], 0.5f))
    check(shiftedSelection.batches().getValue(ChunkSectionLayer.SOLID).single().drawCount == 3)
    D3D12MeshDrawCapture.finishExtraction()
    val shiftedRead = shiftedSelection.retainSubmission()
    splitPage.retire(splitRanges[1])
    val merged = checkNotNull(splitPage.snapshot())
    check(merged.firstRows.contentEquals(intArrayOf(0, 64)) && merged.bounds[1] === shifted.bounds[2])
    check(splitRanges[65].residentRegion == 0 && splitRanges[66].residentRegion == 1)
    check(split.draws[65].vertexAllocation === splitRanges[65] && shifted.draws[64] === merged.draws[63])
    check(shifted.firstRows.contentEquals(intArrayOf(0, 64, 65)))
    val mergedSelection = D3D12MeshDrawCapture.ResidentExtraction(shiftedSelection)
    D3D12MeshDrawCapture.beginExtraction()
    check(mergedSelection.add(splitRanges[66], 1f))
    check(mergedSelection.batches().getValue(ChunkSectionLayer.SOLID).single().drawCount == 1)
    D3D12MeshDrawCapture.finishExtraction()
    val mergedRead = mergedSelection.retainSubmission()
    D3D12MeshDrawCapture.clearExtractionReads()
    splitOwner.retireAll()
    check(splitOwner.closeHeap(splitBuffer))
    check(splitRanges.indices.all { splitRanges[it].allocation.isFreed == (it < 64) })
    shiftedRead.close()
    check(splitRanges.indices.all { splitRanges[it].allocation.isFreed == (it < 66) })
    check(!splitBuffer.isClosed)
    mergedRead.close()
    check(splitBuffer.isClosed && splitRanges.all { it.allocation.isFreed })
    splitPage.close()
    println("PASS resident regions: shifted mask origins, split tails and frozen selection leases")

    val meshes = List(2) {
        object : SectionMesh {
            override fun facesCanSeeEachother(first: Direction, second: Direction): Boolean = true
        }
    }
    val copyLock = ReentrantLock()
    val vertexPages = D3D12TerrainVertexPages(256, 28, copyLock)
    val cpuPages = D3D12TerrainVertexPages(256, 28, copyLock, vertexPages.leases,
        D3D12TerrainVertexPages.RangeReuse.FRESH_CPU_WRITES, indexedExposure = vertexPages.indexedExposure)
    val pageFactory = { capacity: Long -> D3D12GpuBuffer(GpuBuffer.USAGE_VERTEX, capacity) }
    fun publish(pages: D3D12TerrainVertexPages, mesh: SectionMesh, size: Long): D3D12TerrainVertexPages.Reservation =
        copyLock.withLock { pages.reserve(size, pageFactory).also { pages.publish(mesh, it) } }
    val first = meshes[0]
    val firstReservation = copyLock.withLock { vertexPages.reserve(224, pageFactory) }
    check(firstReservation.grew && vertexPages.allocation(first) == null)
    copyLock.withLock { vertexPages.publish(first, firstReservation) }
    val oldAllocation = checkNotNull(vertexPages.allocation(first))
    check(copyLock.withLock { !vertexPages.indexedBufferExposed(first) })
    val oldPage = vertexPages.exposeIndexedBuffer(oldAllocation)
    check(copyLock.withLock { vertexPages.indexedBufferExposed(first) })
    val oldRead = vertexPages.leases.requireAllocation(oldAllocation).retainRead()
    val failedReservation = copyLock.withLock { vertexPages.reserve(224, pageFactory) }
    val failedRead = failedReservation.allocation.retainRead()
    copyLock.withLock { vertexPages.discard(failedReservation) }
    val failedPage = failedRead.allocation.buffer
    check(vertexPages.allocation(first) === oldAllocation && !failedPage.isClosed && !vertexPages.releaseEmptyPages())
    failedRead.close()
    check(vertexPages.releaseEmptyPages() && failedPage.isClosed)

    val next = copyLock.withLock { vertexPages.reserve(224, pageFactory) }
    check(next.grew && vertexPages.allocation(first) === oldAllocation)
    copyLock.withLock { vertexPages.publish(first, next) }
    val replacement = checkNotNull(vertexPages.allocation(first))
    check(vertexPages.buffer(replacement) !== oldPage && !oldAllocation.isFreed)
    check(copyLock.withLock { !vertexPages.indexedBufferExposed(first) })
    check(publish(cpuPages, first, 224).grew)
    val cpuAllocation = checkNotNull(cpuPages.allocation(first))
    vertexPages.exposeIndexedBuffer(cpuAllocation)
    check(copyLock.withLock { vertexPages.indexedBufferExposed(first) })
    vertexPages.exposeIndexedBuffer(replacement)
    vertexPages.exposeIndexedBuffer(replacement)
    cpuPages.retire(first)
    check(copyLock.withLock { vertexPages.indexedBufferExposed(first) })
    vertexPages.retire(first)
    check(copyLock.withLock { !vertexPages.indexedBufferExposed(first) })
    check(vertexPages.allocation(first) == null && replacement.isFreed)
    check(vertexPages.releaseEmptyPages())
    cpuPages.close()
    val oversized = meshes[1]
    val bigReservation = publish(vertexPages, oversized, 336)
    check(bigReservation.grew && bigReservation.allocation.byteLength == 336L)
    val oversizedAllocation = checkNotNull(vertexPages.allocation(oversized))
    val oversizedPage = vertexPages.buffer(oversizedAllocation)
    vertexPages.retire(oversized)
    check(oversizedAllocation.isFreed && vertexPages.releaseEmptyPages() && oversizedPage.isClosed)
    vertexPages.close()
    check(!oldPage.isClosed)
    val submittedRead = copyLock.withLock {
        java.util.concurrent.CompletableFuture.supplyAsync {
            val allocation = oldRead.allocation
            val group = allocation.owner.retainGroup(listOf(allocation, allocation))
            oldRead.close()
            oldRead.close()
            group
        }.get(5, java.util.concurrent.TimeUnit.SECONDS)
    }
    check(!oldAllocation.isFreed && !oldPage.isClosed)
    copyLock.withLock {
        java.util.concurrent.CompletableFuture.runAsync { submittedRead.close() }
            .get(5, java.util.concurrent.TimeUnit.SECONDS)
    }
    submittedRead.close()
    check(oldAllocation.isFreed && oldPage.isClosed)
    check(runCatching { oldRead.allocation.retainRead() }.exceptionOrNull() is TerrainGeometryReadFailure.RetiredAllocation)

    val exposed = D3D12TerrainVertexPages(4096, 32, copyLock)
    publish(exposed, first, 56)
    val exposedBuffer = exposed.exposeIndexedBuffer(checkNotNull(exposed.allocation(first)))
    copyLock.withLock { exposed.discard(exposed.reserve(56, pageFactory)) }
    check(copyLock.withLock { !exposed.indexedBufferExposed(oversized) })
    val exposedReservation = publish(exposed, oversized, 56)
    check(!exposedReservation.grew && exposedReservation.allocation.buffer === exposedBuffer)
    check(copyLock.withLock { exposed.indexedBufferExposed(oversized) })
    exposed.close()
    check(copyLock.withLock { !exposed.indexedBufferExposed(first) && !exposed.indexedBufferExposed(oversized) })

    val freshWrites = D3D12TerrainVertexPages(4096, 32, copyLock, reuse = D3D12TerrainVertexPages.RangeReuse.FRESH_CPU_WRITES)
    val writable = publish(freshWrites, first, 56).allocation
    freshWrites.exposeIndexedBuffer(writable.allocation)
    val nextWrite = publish(freshWrites, oversized, 56)
    check(nextWrite.grew && nextWrite.allocation.buffer !== writable.buffer)
    freshWrites.retire(first)
    check(freshWrites.releaseEmptyPages() && writable.buffer.isClosed)
    check(publish(freshWrites, first, 56).allocation.buffer === nextWrite.allocation.buffer)
    freshWrites.close()

    val firstOversized = D3D12TerrainVertexPages(256, 20, copyLock)
    publish(firstOversized, first, 400)
    val large = firstOversized.leases.requireAllocation(checkNotNull(firstOversized.allocation(first)))
    check(runCatching { large.owner.retainGroup(listOf(large, oldRead.allocation)) }.isFailure)
    val inFlight = large.owner.retainGroup(listOf(large, large))
    firstOversized.retire(first)
    check(!firstOversized.releaseEmptyPages() && !large.buffer.isClosed)
    inFlight.close()
    inFlight.close()
    check(firstOversized.releaseEmptyPages() && large.buffer.isClosed)
    firstOversized.close()
    repeat(128) {
        val pool = D3D12TerrainVertexPages(256, 20, copyLock)
        val fact = publish(pool, first, 80).allocation
        val pin = fact.retainRead()
        val gate = java.util.concurrent.CountDownLatch(1)
        val reader = java.util.concurrent.CompletableFuture.runAsync {
            gate.await()
            try {
                fact.retainRead().use { check(!fact.buffer.isClosed && !fact.allocation.isFreed) }
            } catch (_: TerrainGeometryReadFailure.RetiredAllocation) {
                // The last release won the race.
            }
        }
        val release = java.util.concurrent.CompletableFuture.runAsync {
            gate.await()
            pin.close()
        }
        gate.countDown()
        pool.close()
        java.util.concurrent.CompletableFuture.allOf(reader, release).get(5, java.util.concurrent.TimeUnit.SECONDS)
        check(fact.buffer.isClosed && fact.allocation.isFreed)
        check(runCatching { fact.retainRead() }.exceptionOrNull() is TerrainGeometryReadFailure.RetiredAllocation)
    }
    println("PASS concurrent terrain retirement: owner, final read, detached heap and terminal rejection")

    val previous = D3D12TerrainVertexPages(256, 20, copyLock)
    val oldA = publish(previous, first, 80).allocation
    val oldB = publish(previous, oversized, 80).allocation
    val held = oldA.owner.retainGroup(listOf(oldA, oldB))
    val retiredPages = TerrainGeometryAllocations.Retirements()
    copyLock.withLock {
        retiredPages.enqueue(previous.leases)
        retiredPages.drain(1)
        check(!oldA.buffer.isClosed && !oldB.buffer.isClosed)
        retiredPages.close()
    }
    val nextPages = D3D12TerrainVertexPages(256, 20, copyLock)
    val fresh = publish(nextPages, first, 80).allocation
    check(fresh.generation != oldA.generation && fresh.buffer !== oldA.buffer)
    val submitted = oldB.retainRead()
    held.close()
    check(!oldB.buffer.isClosed && !oldB.allocation.isFreed)
    submitted.close()
    check(oldA.buffer.isClosed && oldA.allocation.isFreed && oldB.allocation.isFreed)
    check(!fresh.buffer.isClosed)
    nextPages.close()
    val storage = TerrainUploadStorage()
    check(storage.capacityFor(0) == 0 && storage.capacityFor(1) == 4096)
    check(storage.capacityFor(4097) == 8192 && storage.capacityFor(524289) == 524289)
    val scratch = checkNotNull(storage.acquire(8192)).limit(4097)
    scratch.putInt(17)
    storage.release(scratch)
    val recycled = checkNotNull(storage.acquire(8192))
    check(recycled === scratch && recycled.position() == 0 && recycled.remaining() == 8192)
    storage.release(recycled)
    val borrowed = java.util.concurrent.CountDownLatch(8)
    val shutdown = java.util.concurrent.CountDownLatch(1)
    java.util.concurrent.Executors.newFixedThreadPool(8).use { workers ->
        val copies = List(8) { id ->
            workers.submit {
                val buffer = checkNotNull(storage.acquire(8192))
                try {
                    buffer.putInt(0, id)
                    borrowed.countDown()
                    shutdown.await()
                    check(buffer.getInt(0) == id)
                } finally {
                    storage.release(buffer)
                }
            }
        }
        try {
            check(borrowed.await(30, java.util.concurrent.TimeUnit.SECONDS))
            storage.close()
        } finally {
            shutdown.countDown()
        }
        for (copy in copies) copy.get()
    }
    check(storage.acquire(8192) == null)
    println("PASS terrain worker storage: exact limit, exclusive borrows and late returns")

    val frameBudget = TerrainSectionUploads.LoadingBudget()
    check(frameBudget.admit(8 shl 20) && !frameBudget.admit(1))
    frameBudget.reset()
    check(frameBudget.admit(9 shl 20) && !frameBudget.admit(1))
    val emptyBudget = TerrainSectionUploads.LoadingBudget()
    repeat(48) { check(emptyBudget.admit(0)) }
    check(!emptyBudget.admit(0))
    println("PASS old generation, delayed submission, loading bytes and batch limits")

    val movable = D3D12TerrainVertexPages(256, 20, copyLock)
    publish(movable, first, 224)
    val targetPage = movable.buffer(checkNotNull(movable.allocation(first)))
    publish(movable, oversized, 40)
    val oldCompact = copyLock.withLock { checkNotNull(movable.publishedAllocation(oversized)) }
    val priorFrame = oldCompact.retainRead()
    movable.retire(first)
    val cancelledMove = copyLock.withLock { checkNotNull(movable.reserveRelocation()) }
    check(cancelledMove.source.allocation === oldCompact && cancelledMove.destination.allocation.buffer === targetPage)
    copyLock.withLock { movable.discard(cancelledMove.destination) }
    cancelledMove.source.close()
    check(copyLock.withLock { movable.publishedAllocation(oversized) } === oldCompact)
    val move = copyLock.withLock { checkNotNull(movable.reserveRelocation()) }
    val relocated = move.destination.allocation
    check(copyLock.withLock { movable.publishedAllocation(oversized) } === oldCompact)
    check(move.source.allocation.byteLength == relocated.byteLength)
    val copying = relocated.retainRead()
    copyLock.withLock { movable.publish(move.mesh, move.destination) }
    val current = copyLock.withLock { checkNotNull(movable.publishedAllocation(oversized)) }
    check(current === relocated && current.buffer === targetPage)
    copying.close()
    move.source.close()
    check(!movable.releaseEmptyPages() && !oldCompact.buffer.isClosed)
    priorFrame.close()
    check(movable.releaseEmptyPages() && oldCompact.buffer.isClosed)
    movable.close()
    println("PASS compact terrain relocation: failed copy, new mapping and previous frame retirement")
    println("PASS terrain vertex pages: publish after copy, failed copy keeps old allocation, cross-page retirement")
}
