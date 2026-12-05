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
import net.minecraft.core.Direction
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

fun main() {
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

    val meshes = List(2) {
        object : SectionMesh {
            override fun facesCanSeeEachother(first: Direction, second: Direction): Boolean = true
        }
    }
    val copyLock = ReentrantLock()
    val vertexPages = D3D12TerrainVertexPages(256, 28, copyLock)
    val pageFactory = { capacity: Long -> D3D12GpuBuffer(GpuBuffer.USAGE_VERTEX, capacity) }
    val first = meshes[0]
    check(vertexPages.upload(first, 224, pageFactory) { check(vertexPages.allocation(first) == null) })
    val oldAllocation = checkNotNull(vertexPages.allocation(first))
    check(copyLock.withLock { !vertexPages.indexedBufferExposed(first) })
    val oldPage = vertexPages.exposeIndexedBuffer(oldAllocation)
    check(copyLock.withLock { vertexPages.indexedBufferExposed(first) })
    val oldRead = vertexPages.leases.requireAllocation(oldAllocation).retainRead()
    var failedRead: TerrainGeometryAllocations.ReadLease? = null
    val copyFailure = IllegalStateException("Copy result unknown")
    check(runCatching {
        vertexPages.upload(first, 224, pageFactory) {
            failedRead = it.retainRead()
            throw copyFailure
        }
    }.exceptionOrNull() === copyFailure)
    val failedPage = checkNotNull(failedRead).allocation.buffer
    check(vertexPages.allocation(first) === oldAllocation && !failedPage.isClosed && !vertexPages.releaseEmptyPages())
    checkNotNull(failedRead).close()
    check(vertexPages.releaseEmptyPages() && failedPage.isClosed)

    check(vertexPages.upload(first, 224, pageFactory) { check(vertexPages.allocation(first) === oldAllocation) })
    val replacement = checkNotNull(vertexPages.allocation(first))
    check(vertexPages.buffer(replacement) !== oldPage && !oldAllocation.isFreed)
    check(copyLock.withLock { !vertexPages.indexedBufferExposed(first) })
    vertexPages.retire(first)
    check(vertexPages.allocation(first) == null && replacement.isFreed)
    check(vertexPages.releaseEmptyPages())
    val oversized = meshes[1]
    check(vertexPages.upload(oversized, 336, pageFactory) { check(it.byteLength == 336L) })
    val oversizedAllocation = checkNotNull(vertexPages.allocation(oversized))
    val oversizedPage = vertexPages.buffer(oversizedAllocation)
    vertexPages.retire(oversized)
    check(oversizedAllocation.isFreed && vertexPages.releaseEmptyPages() && oversizedPage.isClosed)
    vertexPages.close()
    check(!oldPage.isClosed)
    oldRead.close()
    check(oldAllocation.isFreed && oldPage.isClosed)
    val firstOversized = D3D12TerrainVertexPages(256, 20, ReentrantLock())
    firstOversized.upload(first, 400, pageFactory) {}
    val large = firstOversized.leases.requireAllocation(checkNotNull(firstOversized.allocation(first)))
    check(runCatching { large.owner.retainGroup(listOf(large, oldRead.allocation)) }.isFailure)
    val inFlight = large.owner.retainGroup(listOf(large, large))
    firstOversized.retire(first)
    check(!firstOversized.releaseEmptyPages() && !large.buffer.isClosed)
    inFlight.close()
    inFlight.close()
    check(firstOversized.releaseEmptyPages() && large.buffer.isClosed)
    firstOversized.close()
    val movable = D3D12TerrainVertexPages(256, 20, copyLock)
    movable.upload(first, 224, pageFactory) {}
    val targetPage = movable.buffer(checkNotNull(movable.allocation(first)))
    movable.upload(oversized, 40, pageFactory) {}
    val oldCompact = copyLock.withLock { checkNotNull(movable.publishedAllocation(oversized)) }
    val priorFrame = oldCompact.retainRead()
    movable.retire(first)
    check(runCatching {
        movable.relocateSparsePage { source, destination ->
            check(source === oldCompact && destination.buffer === targetPage)
            throw copyFailure
        }
    }.exceptionOrNull() === copyFailure)
    check(copyLock.withLock { movable.publishedAllocation(oversized) } === oldCompact)
    val copying = mutableListOf<TerrainGeometryAllocations.ReadLease>()
    var relocated: TerrainGeometryAllocations.Allocation? = null
    check(movable.relocateSparsePage { source, destination ->
        check(movable.publishedAllocation(oversized) === oldCompact && source.byteLength == destination.byteLength)
        relocated = destination
        copying += source.retainRead()
        copying += destination.retainRead()
    })
    val current = copyLock.withLock { checkNotNull(movable.publishedAllocation(oversized)) }
    check(current === relocated && current.buffer === targetPage)
    copying.forEach { it.close() }
    check(!movable.releaseEmptyPages() && !oldCompact.buffer.isClosed)
    priorFrame.close()
    check(movable.releaseEmptyPages() && oldCompact.buffer.isClosed)
    movable.close()
    println("PASS compact terrain relocation: failed copy, new mapping and previous frame retirement")
    println("PASS terrain vertex pages: publish after copy, failed copy keeps old allocation, cross-page retirement")
}
