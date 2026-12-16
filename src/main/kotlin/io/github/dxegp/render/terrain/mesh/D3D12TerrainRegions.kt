package io.github.dxegp.render.terrain.mesh

import com.mojang.renderpearl.api.buffers.GpuBuffer
import com.mojang.renderpearl.api.buffers.GpuBufferSlice
import io.github.dxegp.d3d12.resource.D3D12GpuBuffer
import io.github.dxegp.d3d12.resource.D3D12TransientMemory
import io.github.dxegp.d3d12.resource.D3D12UploadAllocation
import io.github.dxegp.d3d12.resource.D3D12UploadRead
import io.github.dxegp.d3d12.resource.D3D12UploadRecording
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap
import it.unimi.dsi.fastutil.objects.ObjectArrayList
import it.unimi.dsi.fastutil.objects.Reference2IntLinkedOpenHashMap
import net.minecraft.client.renderer.DynamicGpuData
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import net.minecraft.core.SectionPos
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.LongBuffer
import java.util.concurrent.atomic.AtomicReferenceArray

internal class D3D12TerrainRegionPage(val layer: ChunkSectionLayer) : AutoCloseable {
    private val regions = Long2ObjectLinkedOpenHashMap<Region>()
    private var sectionCount = 0
    private val geometryUses = Reference2IntLinkedOpenHashMap<D3D12SectionGeometry.LayerUpload>()
    private var geometrySelection: GeometrySelection? = null
    private val spareFades = AtomicReferenceArray<FloatArray>(4)
    private var meshletCount = 0L
    private var layout: Layout? = null
    // Only the collector under copyLock uses these indices. A page never retains its previous extraction.
    internal var selectionId = 0L
    internal var selectionIndex = -1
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
        val current = regions.get(key)
        check(vertex.residentGroup == null || vertex.residentGroup === current) {
            "Terrain allocation already belongs to another region"
        }
        val draw = D3D12MeshDrawCapture.DrawSnapshot(Math.toIntExact(vertex.offset / stride), origin, geometry, vertex)
        val group = current ?: Region(key).also { regions.put(key, it) }
        val previous = group.publish(draw)
        if (previous == null) sectionCount++
        if (previous?.geometry !== geometry) {
            if (geometryUses.addTo(geometry, 1) == 0) geometrySelection = null
            meshletCount += geometry.meshlets.size
            if (previous != null) unpublishGeometry(previous.geometry)
        }
        layout = null
    }

    fun retire(vertex: TerrainGeometryAllocations.Allocation) {
        val group = vertex.residentGroup ?: return
        if (regions.get(group.key) !== group) return
        unpublishGeometry(group.retire(vertex).geometry)
        if (group.isEmpty()) regions.remove(group.key)
        sectionCount--
        layout = null
    }

    private fun unpublishGeometry(geometry: D3D12SectionGeometry.LayerUpload) {
        val count = geometryUses.getInt(geometry)
        check(count > 0)
        if (count == 1) {
            geometryUses.removeInt(geometry)
            geometrySelection = null
        } else geometryUses.put(geometry, count - 1)
        meshletCount -= geometry.meshlets.size
    }

    // An extraction owns the array until its last submission retires, possibly on another thread.
    fun acquireFades(rows: Int): FloatArray {
        for (slot in 0 until spareFades.length()) {
            val values = spareFades.get(slot) ?: continue
            if (!spareFades.compareAndSet(slot, values, null)) continue
            if (values.size < rows) continue
            values.fill(1f, 0, rows)
            return values
        }
        val capacity = if (rows <= MAX_POOLED_FADE_ROWS) maxOf(64, (rows - 1).takeHighestOneBit() * 2) else rows
        return FloatArray(capacity).also { it.fill(1f, 0, rows) }
    }

    fun recycleFades(values: FloatArray) {
        if (values.size > MAX_POOLED_FADE_ROWS) return
        for (slot in 0 until spareFades.length()) {
            if (spareFades.compareAndSet(slot, null, values)) return
        }
    }

    // Only the dispatcher mutates these groups. A Layout copies the rows and shares immutable bounds.
    internal class Region(val key: Long) {
        private val residents = LinkedHashMap<TerrainGeometryAllocations.Allocation, D3D12MeshDrawCapture.DrawSnapshot>()
        private val rows = ObjectArrayList<D3D12MeshDrawCapture.DrawSnapshot>()
        private val bounds = ObjectArrayList<Bounds>(1)
        var firstRow = 0
            private set
        private var firstMask = 0

        fun maskIndex(row: Int) = firstMask + row / SECTIONS_PER_REGION
        fun isEmpty() = residents.isEmpty()

        fun publish(draw: D3D12MeshDrawCapture.DrawSnapshot): D3D12MeshDrawCapture.DrawSnapshot? {
            val vertex = draw.vertexAllocation
            val previous = residents.put(vertex, draw)
            vertex.residentGroup = this
            vertex.residentDraw = draw
            invalidateLayout()
            return previous
        }

        fun retire(vertex: TerrainGeometryAllocations.Allocation): D3D12MeshDrawCapture.DrawSnapshot {
            val previous = checkNotNull(residents.remove(vertex))
            vertex.residentGroup = null
            vertex.rowInRegion = -1
            vertex.residentDraw = null
            invalidateLayout()
            return previous
        }

        private fun invalidateLayout() {
            rows.clear()
            bounds.clear()
        }

        fun appendTo(pageRows: ObjectArrayList<D3D12MeshDrawCapture.DrawSnapshot>, pageBounds: ObjectArrayList<Bounds>) {
            if (rows.isEmpty()) rebuild()
            firstRow = pageRows.size
            firstMask = pageBounds.size
            pageRows.addAll(firstRow, rows)
            pageBounds.addAll(firstMask, bounds)
        }

        private fun rebuild() {
            val entries = residents.values.iterator()
            while (rows.size < residents.size) {
                val count = minOf(residents.size - rows.size, SECTIONS_PER_REGION)
                var minX = Int.MAX_VALUE
                var minY = Int.MAX_VALUE
                var minZ = Int.MAX_VALUE
                var maxX = Int.MIN_VALUE
                var maxY = Int.MIN_VALUE
                var maxZ = Int.MIN_VALUE
                var bounded = true
                repeat(count) {
                    val draw = entries.next()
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
                    draw.vertexAllocation.rowInRegion = rows.size
                    rows.add(draw)
                }
                bounds.add(Bounds(count, minX, minY, minZ, maxX, maxY, maxZ, bounded))
            }
        }
    }

    fun hasLayout(snapshot: Layout): Boolean = layout === snapshot && !closed

    fun snapshot(): Layout? {
        layout?.let { return it }
        if (sectionCount !in 1..MAX_SECTIONS) return null
        val rows = ObjectArrayList<D3D12MeshDrawCapture.DrawSnapshot>(sectionCount)
        val bounds = ObjectArrayList<Bounds>(regions.size)
        for (group in regions.values) group.appendTo(rows, bounds)
        check(rows.size == sectionCount)
        val selection = geometrySelection ?: run {
            val unique = if (geometryUses.size == rows.size) D3D12MeshletResidency.Selection(rows)
                else D3D12MeshletResidency.Selection(geometryUses.keys)
            GeometrySelection(unique).also { geometrySelection = it }
        }
        return Layout(rows, bounds, selection, meshletCount).also { layout = it }
    }

    @Synchronized
    fun candidates(snapshot: Layout, descriptors: D3D12MeshletResidency.PreparedDescriptors,
        staging: D3D12TransientMemory, recording: D3D12UploadRecording): GpuBufferSlice {
        val table = candidateTable
        if (table?.layout === snapshot && table.offsetEpoch == descriptors.offsetEpoch &&
            descriptors.selection === snapshot.geometries &&
            staging.retainPreparedUploadRead(table.slice) is D3D12UploadRead.Available) return table.slice
        val bytes = snapshot.byteLength
        if (closed) {
            return staging.writeTerrainInput(recording, bytes) { snapshot.pack(it, descriptors) }
        }

        val available = table?.storage?.availableSlot(bytes) ?: -1
        val storage = if (available >= 0) checkNotNull(table).storage else CandidateStorage(bytes, layer)
        val slot = available.coerceAtLeast(0)
        val offset = slot * storage.stride
        val buffer = storage.buffer
        var allocation: D3D12UploadAllocation? = null
        val published = try {
            val slice = buffer.slice(offset, bytes)
            allocation = buffer.registerUploadAllocation(offset, bytes)
            buffer.map(offset, bytes, false, true).use { view -> snapshot.pack(view.data(), descriptors) }
            val next = CandidateTable(snapshot, descriptors.offsetEpoch, storage, allocation, slice)
            check(staging.retainPreparedUploadRead(slice) is D3D12UploadRead.Available)
            next
        } catch (failure: Throwable) {
            if (available < 0) buffer.close() else allocation?.let(buffer::retireUploadAllocation)
            throw failure
        }
        storage.versions[slot] = published.allocation
        candidateTable = published
        if (table != null) {
            if (storage === table.storage) buffer.retireUploadAllocation(table.allocation)
            else table.storage.buffer.close()
        }
        return published.slice
    }

    @Synchronized
    override fun close() {
        closed = true
        candidateTable?.storage?.buffer?.close()
        candidateTable = null
    }

    private class CandidateStorage(bytes: Long, layer: ChunkSectionLayer) {
        // Match the terrain staging page so frequent layout changes can reuse the same raw SRV pool.
        val stride = maxOf(MAX_SPARE_CANDIDATE_BYTES / CANDIDATE_VERSIONS_PER_BUFFER, alignCandidate(bytes))
        val versions = arrayOfNulls<D3D12UploadAllocation>(CANDIDATE_VERSIONS_PER_BUFFER)
        val buffer = D3D12GpuBuffer(
            GpuBuffer.USAGE_MAP_WRITE or GpuBuffer.USAGE_COPY_SRC or D3D12GpuBuffer.USAGE_TERRAIN_RAW_SRV,
            minOf(stride * versions.size, bytes + MAX_SPARE_CANDIDATE_BYTES),
            "Terrain ${layer.name} resident candidates")

        fun availableSlot(bytes: Long): Int {
            if (bytes > stride) return -1
            for (slot in versions.indices) {
                if (bytes > buffer.size() - slot * stride) break
                // The published version must survive a failed pack, even if its last reader has finished.
                if (versions[slot]?.canReuseRange != false) return slot
            }
            return -1
        }
    }

    private class CandidateTable(val layout: Layout, val offsetEpoch: Long, val storage: CandidateStorage,
        val allocation: D3D12UploadAllocation, val slice: GpuBufferSlice)

    internal class Bounds(val count: Int, val minX: Int, val minY: Int, val minZ: Int,
        val maxX: Int, val maxY: Int, val maxZ: Int, val bounded: Boolean) {
        // Only the collector under copyLock updates this reference. Earlier regions can move its first row.
        var lastRead: D3D12MeshDrawCapture.RegionRead? = null

        // Only the page's synchronized packer can update this CPU copy.
        private val words = LongArray(count * SECTION_WORDS)
        private var offsetEpoch = 0L

        fun writeRows(destination: LongBuffer, layout: Layout, first: Int,
            descriptors: D3D12MeshletResidency.PreparedDescriptors) {
            val matched = descriptors.selection === layout.geometries
            if (!matched || offsetEpoch != descriptors.offsetEpoch) {
                offsetEpoch = 0L
                var word = 0
                for (row in first until first + count) {
                    val draw = layout.draws[row]
                    val geometry = draw.geometry
                    val offset = if (matched) descriptors.residentOffset(geometry, row) else descriptors.offset(geometry)
                    words[word++] = pair(draw.baseVertex, draw.baseVertex / D3D12MeshletBuilder.VERTICES_PER_QUAD)
                    words[word++] = pair(offset, geometry.meshlets.size)
                    words[word++] = pair(draw.section.x(), draw.section.y())
                    words[word++] = pair(draw.section.z(), 1f.toRawBits())
                    words[word++] = pair(row, if (geometry.bounded) 1 else 0)
                }
                if (matched) offsetEpoch = descriptors.offsetEpoch
            } else if (words[SECTION_WORDS - 1].toInt() != first) {
                // A resize in an earlier region only shifts the page-local row index.
                for (local in 0 until count) {
                    val word = (local + 1) * SECTION_WORDS - 1
                    words[word] = (words[word] and -0x100000000L) or (first + local).toLong()
                }
            }
            destination.put(words)
        }
    }

    internal class GeometrySelection(val geometries: D3D12MeshletResidency.Selection) {
        @Volatile var descriptors: D3D12MeshletResidency.PreparedDescriptors? = null
    }

    internal class Layout(val draws: List<D3D12MeshDrawCapture.DrawSnapshot>, val bounds: List<Bounds>,
        private val geometrySelection: GeometrySelection, val meshletCount: Long) {
        val geometries get() = geometrySelection.geometries
        var descriptors: D3D12MeshletResidency.PreparedDescriptors?
            get() = geometrySelection.descriptors
            set(value) { geometrySelection.descriptors = value }
        val byteLength = draws.size * SECTION_BYTES + bounds.size * REGION_BYTES
        val firstRows = IntArray(bounds.size)

        init {
            var first = 0
            for (index in bounds.indices) {
                firstRows[index] = first
                first += bounds[index].count
            }
            check(first == draws.size)
        }

        fun pack(destination: ByteBuffer, descriptors: D3D12MeshletResidency.PreparedDescriptors) {
            val words = destination.order(ByteOrder.LITTLE_ENDIAN).asLongBuffer()
            for (index in bounds.indices) bounds[index].writeRows(words, this, firstRows[index], descriptors)
            for (index in bounds.indices) {
                val region = bounds[index]
                words.put(pair(region.minX, region.minY))
                words.put(pair(region.minZ, firstRows[index]))
                words.put(pair(region.maxX, region.maxY))
                words.put(pair(region.maxZ, if (region.bounded) region.count or Int.MIN_VALUE else region.count))
            }
            destination.position(destination.position() + words.position() * Long.SIZE_BYTES)
        }
    }

    private companion object {
        const val SECTION_WORDS = 5
        const val SECTION_BYTES = SECTION_WORDS * Long.SIZE_BYTES.toLong()
        const val REGION_BYTES = 32L
        const val MAX_POOLED_FADE_ROWS = 16 * 1024
        const val SECTIONS_PER_REGION = 64
        const val MAX_SECTIONS = 65535 * 64
        const val CANDIDATE_ALIGNMENT = 256L
        const val CANDIDATE_VERSIONS_PER_BUFFER = 4
        const val MAX_SPARE_CANDIDATE_BYTES = 512L * 1024L

        fun pair(low: Int, high: Int) = (low.toLong() and 0xffffffffL) or (high.toLong() shl 32)

        fun alignCandidate(bytes: Long): Long =
            (bytes + CANDIDATE_ALIGNMENT - 1L) / CANDIDATE_ALIGNMENT * CANDIDATE_ALIGNMENT
    }
}
