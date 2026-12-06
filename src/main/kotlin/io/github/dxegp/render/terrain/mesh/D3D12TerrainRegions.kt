package io.github.dxegp.render.terrain.mesh

import com.mojang.renderpearl.api.buffers.GpuBuffer
import com.mojang.renderpearl.api.buffers.GpuBufferSlice
import io.github.dxegp.d3d12.resource.D3D12GpuBuffer
import io.github.dxegp.d3d12.resource.D3D12TransientMemory
import io.github.dxegp.d3d12.resource.D3D12UploadAllocation
import io.github.dxegp.d3d12.resource.D3D12UploadRead
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap
import net.minecraft.client.renderer.DynamicGpuData
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import net.minecraft.core.SectionPos
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.IdentityHashMap

internal class D3D12TerrainRegionPage(val layer: ChunkSectionLayer) : AutoCloseable {
    private val regions = LinkedHashMap<Long, LinkedHashMap<TerrainGeometryAllocations.Allocation, D3D12MeshDrawCapture.DrawSnapshot>>()
    private val regionKeys = IdentityHashMap<TerrainGeometryAllocations.Allocation, Long>()
    private var layout: Layout? = null
    private var candidateTable: CandidateTable? = null
    private var closed = false

    private fun region(node: Long): Long =
        SectionPos.asLong(SectionPos.x(node) shr 2, SectionPos.y(node) shr 2, SectionPos.z(node) shr 2)

    fun publish(node: Long, geometry: D3D12SectionGeometry.LayerUpload, vertex: TerrainGeometryAllocations.Allocation) {
        val stride = D3D12MeshletBuilder.VERTEX_STRIDE
        require(layer.name == geometry.layer && vertex.offset % stride == 0L)
        vertex.requireRange(vertex.buffer, vertex.offset, geometry.vertexBytes.toLong())
        val origin = DynamicGpuData.ChunkSectionInfo(SectionPos.sectionToBlockCoord(SectionPos.x(node)),
            SectionPos.sectionToBlockCoord(SectionPos.y(node)), SectionPos.sectionToBlockCoord(SectionPos.z(node)), 1f)
        val key = region(node)
        regions.getOrPut(key) { LinkedHashMap() }[vertex] =
            D3D12MeshDrawCapture.DrawSnapshot(Math.toIntExact(vertex.offset / stride), origin, geometry, vertex)
        regionKeys[vertex] = key
        layout = null
    }

    fun retire(vertex: TerrainGeometryAllocations.Allocation) {
        val key = regionKeys.remove(vertex) ?: return
        val residents = regions.getValue(key)
        checkNotNull(residents.remove(vertex))
        if (residents.isEmpty()) regions.remove(key)
        layout = null
    }

    fun snapshot(): Layout? {
        layout?.let { return it }
        if (regionKeys.size !in 1..MAX_SECTIONS) return null
        val rows = ArrayList<D3D12MeshDrawCapture.DrawSnapshot>(regionKeys.size)
        val bounds = ArrayList<Bounds>()
        for (region in regions.values) {
            val residents = region.values.iterator()
            val regionEnd = rows.size + region.size
            while (rows.size < regionEnd) {
                val first = rows.size
                val end = minOf(regionEnd, first + SECTIONS_PER_REGION)
                var minX = Int.MAX_VALUE
                var minY = Int.MAX_VALUE
                var minZ = Int.MAX_VALUE
                var maxX = Int.MIN_VALUE
                var maxY = Int.MIN_VALUE
                var maxZ = Int.MIN_VALUE
                var bounded = true
                while (rows.size < end) {
                    val draw = residents.next()
                    val x = draw.section.x()
                    val y = draw.section.y()
                    val z = draw.section.z()
                    minX = minOf(minX, x)
                    minY = minOf(minY, y)
                    minZ = minOf(minZ, z)
                    maxX = maxOf(maxX, x)
                    maxY = maxOf(maxY, y)
                    maxZ = maxOf(maxZ, z)
                    bounded = bounded && draw.geometry.bounded
                    rows.add(draw)
                }
                bounds += Bounds(first, end, minX, minY, minZ, maxX, maxY, maxZ, bounded)
            }
        }
        return Layout(rows, bounds).also { layout = it }
    }

    @Synchronized
    fun candidates(snapshot: Layout, descriptors: D3D12MeshletResidency.PreparedDescriptors,
        staging: D3D12TransientMemory): GpuBufferSlice {
        val table = candidateTable
        if (table?.layout === snapshot && table.atlasGeneration == descriptors.generation &&
            staging.retainPreparedUploadRead(table.slice) is D3D12UploadRead.Available) return table.slice
        val bytes = snapshot.byteLength
        if (closed) {
            return staging.writeIntoStagingBlock(bytes, CANDIDATE_ALIGNMENT, D3D12GpuBuffer.USAGE_TERRAIN_RAW_SRV) { destination ->
                snapshot.pack(destination, descriptors)
                bytes
            }.getOrThrow().first
        }

        // A table can remain in flight across several rebuilds. Append without rewriting previous offsets.
        val nextOffset = table?.slice?.let { alignCandidate(it.offset() + it.length()) } ?: 0L
        val reused = table?.takeIf {
            it.versionCount < CANDIDATE_VERSIONS_PER_BUFFER && bytes <= it.buffer.size() - nextOffset
        }
        val offset = if (reused != null) nextOffset else 0L
        val buffer = reused?.buffer ?: D3D12GpuBuffer(
            GpuBuffer.USAGE_MAP_WRITE or GpuBuffer.USAGE_COPY_SRC or D3D12GpuBuffer.USAGE_TERRAIN_RAW_SRV,
            bytes + minOf(alignCandidate(bytes) * (CANDIDATE_VERSIONS_PER_BUFFER - 1), MAX_SPARE_CANDIDATE_BYTES),
            "Terrain ${layer.name} resident candidates")
        var allocation: D3D12UploadAllocation? = null
        val slice = buffer.slice(offset, bytes)
        try {
            allocation = buffer.registerUploadAllocation(offset, bytes)
            buffer.map(offset, bytes, false, true).use { view -> snapshot.pack(view.data(), descriptors) }
            check(staging.retainPreparedUploadRead(slice) is D3D12UploadRead.Available)
        } catch (failure: Throwable) {
            if (reused == null) buffer.close() else allocation?.let(buffer::retireUploadAllocation)
            throw failure
        }
        candidateTable = CandidateTable(snapshot, descriptors.generation, checkNotNull(allocation), slice,
            (reused?.versionCount ?: 0) + 1)
        if (reused != null) buffer.retireUploadAllocation(reused.allocation) else table?.buffer?.close()
        return slice
    }

    @Synchronized
    override fun close() {
        closed = true
        candidateTable?.buffer?.close()
        candidateTable = null
    }

    private class CandidateTable(val layout: Layout, val atlasGeneration: Long, val allocation: D3D12UploadAllocation,
        val slice: GpuBufferSlice, val versionCount: Int) {
        val buffer get() = allocation.buffer
    }

    internal class Bounds(val first: Int, val end: Int, val minX: Int, val minY: Int, val minZ: Int,
        val maxX: Int, val maxY: Int, val maxZ: Int, val bounded: Boolean)

    internal class Layout(val draws: List<D3D12MeshDrawCapture.DrawSnapshot>, val bounds: List<Bounds>) {
        val byteLength = draws.size * SECTION_BYTES + bounds.size * REGION_BYTES
        val drawIndices = Reference2IntOpenHashMap<TerrainGeometryAllocations.Allocation>(draws.size).apply {
            defaultReturnValue(-1)
            for ([index, draw] in draws.withIndex()) put(draw.vertexAllocation, index)
        }
        val regionIndices = IntArray(draws.size).also { indices ->
            for ([index, region] in bounds.withIndex()) indices.fill(index, region.first, region.end)
        }
        val geometries = draws.map { it.geometry }.distinct()
        var descriptors: D3D12MeshletResidency.PreparedDescriptors? = null

        fun pack(destination: ByteBuffer, descriptors: D3D12MeshletResidency.PreparedDescriptors) {
            destination.order(ByteOrder.LITTLE_ENDIAN)
            for ([index, draw] in draws.withIndex()) {
                destination.putInt(draw.baseVertex).putInt(draw.baseVertex / D3D12MeshletBuilder.VERTICES_PER_QUAD)
                destination.putInt(descriptors.offset(draw.geometry)).putInt(draw.geometry.meshlets.size)
                destination.putInt(draw.section.x()).putInt(draw.section.y()).putInt(draw.section.z())
                destination.putFloat(1f).putInt(index).putInt(if (draw.geometry.bounded) 1 else 0)
            }
            for (region in bounds) {
                destination.putInt(region.minX).putInt(region.minY).putInt(region.minZ).putInt(region.first)
                destination.putInt(region.maxX).putInt(region.maxY).putInt(region.maxZ)
                val count = region.end - region.first
                destination.putInt(if (region.bounded) count or Int.MIN_VALUE else count)
            }
        }
    }

    private companion object {
        const val SECTION_BYTES = 40L
        const val REGION_BYTES = 32L
        const val SECTIONS_PER_REGION = 64
        const val MAX_SECTIONS = 65535 * 64
        const val CANDIDATE_ALIGNMENT = 256L
        const val CANDIDATE_VERSIONS_PER_BUFFER = 4
        const val MAX_SPARE_CANDIDATE_BYTES = 512L * 1024L

        fun alignCandidate(bytes: Long): Long =
            (bytes + CANDIDATE_ALIGNMENT - 1L) / CANDIDATE_ALIGNMENT * CANDIDATE_ALIGNMENT
    }
}
