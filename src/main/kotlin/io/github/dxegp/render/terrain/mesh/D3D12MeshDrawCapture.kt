package io.github.dxegp.render.terrain.mesh

import com.mojang.renderpearl.api.buffers.GpuBuffer
import com.mojang.renderpearl.api.buffers.GpuBufferSlice
import net.minecraft.client.renderer.DynamicGpuData
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import java.nio.ByteOrder
import java.nio.ByteBuffer
import java.util.EnumMap
import java.util.IdentityHashMap
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import it.unimi.dsi.fastutil.objects.ReferenceLinkedOpenHashSet
import io.github.dxegp.d3d12.resource.D3D12TransientMemory
import io.github.dxegp.d3d12.resource.D3D12GpuBuffer
import io.github.dxegp.d3d12.resource.D3D12UploadRead
import io.github.dxegp.d3d12.resource.D3D12UploadRecording
import io.github.dxegp.d3d12.command.D3D12TerrainPreparedFacts
import io.github.dxegp.d3d12.command.D3D12TerrainBatch
import io.github.dxegp.d3d12.ffi.MCDR_ABI.TerrainCandidateLayout

object D3D12MeshDrawCapture {
    private const val REGION_SECTIONS = Long.SIZE_BITS
    private const val REGION_BYTES = 32
    private const val MIN_REGION_SECTIONS = 16
    internal interface FrameTerrain {
        var terrainBatches: Map<ChunkSectionLayer, List<TerrainBatch>>
    }

    internal interface TerrainPass {
        fun drawTerrainLayer(batches: List<TerrainBatch>)
    }

    internal interface TerrainBatch : D3D12TerrainBatch {
        val quadsPerMeshlet: Int
        val requiredVertexBytes: Long
        fun prepareTables(layer: String, vertex: GpuBuffer, vertexOffset: Long, recording: D3D12UploadRecording,
            staging: D3D12TransientMemory, residency: D3D12MeshletResidency,
            candidateLayout: TerrainCandidateLayout): BatchTables?
    }

    private val nextResidentSelection = AtomicLong()

    internal class ResidentExtraction(previous: ResidentExtraction? = null) {
        val id = nextResidentSelection.incrementAndGet().also { check(it > 0L) }
        private val pages = ArrayList<ResidentBatch>()
        private val previousId = previous?.id ?: 0L
        private var previousPages = previous?.pages
        private var registered = false
        private var frozen: Map<ChunkSectionLayer, List<TerrainBatch>>? = null
        private val readers = AtomicInteger(1)
        val borrowForRecording = this::retainSubmission

        fun add(allocation: TerrainGeometryAllocations.Allocation, fade: Float): Boolean =
            select(allocation, fade, allocation.heap.residentPage) >= 0L

        fun add(page: D3D12TerrainRegionPage, allocation: TerrainGeometryAllocations.Allocation, fade: Float): Boolean =
            select(allocation, fade, page) >= 0L

        // Page ordinal and row belong to this membership only. A changed layout needs a new selection.
        fun select(allocation: TerrainGeometryAllocations.Allocation, fade: Float,
            page: D3D12TerrainRegionPage?): Long {
            if (page == null) return -1L
            check(extractionThread === Thread.currentThread() && frozen == null)
            if (page.selectionId != id) beginPage(page)
            val pageIndex = page.selectionIndex
            if (pageIndex < 0) return -1L
            val batch = pages[pageIndex]
            val row = allocation.residentRow
            if (!batch.add(allocation, row, fade)) return -1L
            if (!registered) register()
            return (pageIndex.toLong() shl 32) or row.toLong()
        }

        private fun beginPage(page: D3D12TerrainRegionPage) {
            val prior = if (page.selectionId == previousId) previousPages?.getOrNull(page.selectionIndex) else null
            val layout = page.snapshot()
            page.selectionId = id
            page.selectionIndex = -1
            if (layout == null) return
            val rows = if (prior?.layout === layout) prior.rows else null
            pages.add(ResidentBatch(this, page, layout, rows))
            page.selectionIndex = pages.lastIndex
        }

        fun batches(): Map<ChunkSectionLayer, List<TerrainBatch>> {
            frozen?.let { return it }
            check(readers.get() > 0)
            val batches = EnumMap<ChunkSectionLayer, MutableList<TerrainBatch>>(ChunkSectionLayer::class.java)
            for (batch in pages) {
                if (batch.drawCount == 0) continue
                batch.freeze()
                batches.getOrPut(batch.page.layer) { ArrayList() }.add(batch)
            }
            previousPages = null
            frozen = batches
            return batches
        }

        fun hasCurrentLayouts(): Boolean = pages.all { it.page.hasLayout(it.layout) }

        fun reuse(): Boolean = synchronized(D3D12MeshDrawCapture) {
            check(extractionThread === Thread.currentThread() && nextResident == null)
            if (frozen?.isEmpty() == true) return true
            if (previousResident !== this || frozen == null) return false
            nextResident = this
            true
        }

        // Only a verified unchanged dispatcher revision may reuse the row numbers. Old frames retain their own fades.
        fun copyMembership(): ResidentExtraction? {
            check(extractionThread === Thread.currentThread() && nextResident == null)
            if (previousResident !== this || frozen == null || pages.any { it.drawCount == 0 }) return null
            val next = ResidentExtraction()
            next.register()
            for (prior in pages) {
                val page = prior.page
                check(page.selectionId == id)
                next.pages.add(ResidentBatch(next, page, prior.layout, checkNotNull(prior.rows), prior.drawCount))
                page.selectionId = next.id
                page.selectionIndex = next.pages.lastIndex
            }
            return next
        }

        fun writeFade(location: Long, fade: Float) {
            check(frozen == null && location >= 0L)
            pages[(location ushr 32).toInt()].writeFade(location.toInt(), fade)
        }

        private fun register() = synchronized(D3D12MeshDrawCapture) {
            check(extractionThread === Thread.currentThread() && readers.get() > 0)
            check(nextResident == null || nextResident === this)
            nextResident = this
            registered = true
        }

        // A recording borrows the complete, sealed selection, including the ranges of earlier page layouts.
        internal fun retainSubmission(): AutoCloseable {
            check(frozen != null)
            val closed = AtomicBoolean()
            val lease = AutoCloseable { if (closed.compareAndSet(false, true)) release() }
            check(readers.tryRetain()) { "Resident terrain selection has retired" }
            return lease
        }

        internal fun release() {
            val remaining = readers.decrementAndGet()
            check(remaining >= 0)
            if (remaining == 0) for (batch in pages) batch.release()
        }
    }

    private fun AtomicInteger.tryRetain(): Boolean {
        while (true) {
            val current = get()
            if (current == 0) return false
            check(current in 1 until Int.MAX_VALUE)
            if (compareAndSet(current, current + 1)) return true
        }
    }

    private inline fun forEachRow(first: Int, mask: Long, visit: (Int) -> Unit) {
        var active = mask
        while (active != 0L) {
            visit(first + active.countTrailingZeroBits())
            active = active and (active - 1L)
        }
    }

    // Bounds identity fixes the ordered rows. Never retain an old page layout from a shared region.
    internal class RegionRead(val mask: Long, layout: D3D12TerrainRegionPage.Layout, first: Int) {
        private val readers = AtomicInteger(1)
        var meshlets = 0
            private set
        var maximumQuads = 0
            private set
        var requiredVertexBytes = 0L
            private set

        init {
            var retained = 0L
            try {
                forEachRow(first, mask) { index ->
                    val draw = layout.draws[index]
                    val vertex = draw.vertexAllocation
                    vertex.acquire()
                    retained = retained or (1L shl (index - first))
                    meshlets += draw.geometry.meshlets.size
                    maximumQuads = maxOf(maximumQuads, draw.geometry.maximumMeshletQuads)
                    requiredVertexBytes = maxOf(requiredVertexBytes, vertex.offset + draw.geometry.vertexBytes)
                }
            } catch (failure: Throwable) {
                forEachRow(first, retained) { layout.draws[it].vertexAllocation.release() }
                throw failure
            }
        }

        fun tryRetain() = readers.tryRetain()

        fun release(layout: D3D12TerrainRegionPage.Layout, first: Int) {
            val remaining = readers.decrementAndGet()
            check(remaining >= 0)
            if (remaining == 0) forEachRow(first, mask) { layout.draws[it].vertexAllocation.release() }
        }
    }

    private class ResidentRows(val masks: LongArray, val layout: D3D12TerrainRegionPage.Layout) {
        private val readers = AtomicInteger(1)
        private val regions = arrayOfNulls<RegionRead>(masks.size)
        var meshlets = 0
            private set
        var maximumQuads = 0
            private set
        var requiredVertexBytes = 0L
            private set

        init {
            try {
                for (index in masks.indices) {
                    val mask = masks[index]
                    if (mask == 0L) continue
                    val bounds = layout.bounds[index]
                    val prior = bounds.lastRead
                    val read = if (prior != null && prior.mask == mask && prior.tryRetain()) prior
                        else RegionRead(mask, layout, layout.firstRows[index]).also { bounds.lastRead = it }
                    regions[index] = read
                    meshlets += read.meshlets
                    maximumQuads = maxOf(maximumQuads, read.maximumQuads)
                    requiredVertexBytes = maxOf(requiredVertexBytes, read.requiredVertexBytes)
                }
            } catch (failure: Throwable) {
                release()
                throw failure
            }
        }

        inline fun forEachRow(visit: (Int) -> Unit) {
            for (index in masks.indices) forEachRow(layout.firstRows[index], masks[index], visit)
        }

        fun tryRetain() = readers.tryRetain()

        fun release() {
            val remaining = readers.decrementAndGet()
            check(remaining >= 0)
            if (remaining == 0) for (index in regions.indices) regions[index]?.release(layout, layout.firstRows[index])
        }
    }

    internal fun solidSelection(batches: List<D3D12TerrainBatch>): ResidentExtraction? {
        val first = batches.firstOrNull() as? ResidentBatch ?: return null
        val selection = first.selection
        return selection.takeIf { it.batches()[ChunkSectionLayer.SOLID] === batches }
    }

    private class ResidentBatch(val selection: ResidentExtraction, val page: D3D12TerrainRegionPage,
        val layout: D3D12TerrainRegionPage.Layout, private var previousRows: ResidentRows?,
        inheritedDrawCount: Int = 0) : TerrainBatch {
        private val meshletCapacity = (Int.MAX_VALUE - 32L - layout.draws.size * 32L) / 8L
        private val checkMeshletCapacity = layout.meshletCount > meshletCapacity
        override val vertexBuffer: GpuBuffer get() = layout.draws.first().vertexAllocation.buffer
        override var drawCount = inheritedDrawCount
            private set
        override val quadsPerMeshlet: Int get() = when {
            checkNotNull(rows).maximumQuads > 32 -> 64
            checkNotNull(rows).maximumQuads > 16 -> 32
            else -> 16
        }
        private val inherited = inheritedDrawCount != 0
        private val masks = if (inherited) checkNotNull(previousRows).masks else LongArray(layout.bounds.size)
        private var fades: FloatArray? = null
        private var packedMembership: ByteArray? = null
        private var countedMeshlets = 0
        private var recordedTables: BatchTables? = null
        var rows: ResidentRows? = null
            private set
        override val requiredVertexBytes: Long get() = checkNotNull(rows).requiredVertexBytes

        fun add(allocation: TerrainGeometryAllocations.Allocation, index: Int, fade: Float): Boolean {
            check(!inherited)
            if (index !in layout.draws.indices) return false
            val draw = layout.draws[index]
            if (draw.vertexAllocation !== allocation) return false
            val region = allocation.residentRegion
            val bit = 1L shl (allocation.rowInRegion % REGION_SECTIONS)
            if (masks[region] and bit != 0L) return true
            if (checkMeshletCapacity) {
                val meshlets = draw.geometry.meshlets.size
                if (meshlets > meshletCapacity - countedMeshlets) return false
                countedMeshlets += meshlets
            }
            if (fade != 1f) writeFade(index, fade)
            drawCount++
            masks[region] = masks[region] or bit
            return true
        }

        fun writeFade(index: Int, fade: Float) {
            check(rows == null && index in layout.draws.indices)
            val values = fades ?: page.acquireFades(layout.draws.size).also { fades = it }
            values[index] = fade
        }

        fun freeze() {
            check(rows == null)
            val prior = previousRows
            rows = if (prior != null && masks.contentEquals(prior.masks) && prior.tryRetain()) prior
            else ResidentRows(masks, layout)
            previousRows = null
        }

        fun release() {
            rows?.release()
            val values = fades ?: return
            fades = null
            page.recycleFades(values)
        }

        private fun packMembership(packed: ByteBuffer) {
            packed.order(ByteOrder.LITTLE_ENDIAN)
            var offset = 0
            for (mask in masks) {
                packed.putLong(mask).putInt(offset)
                offset += mask.countOneBits()
            }
            check(offset == drawCount)
            val values = fades
            if (values == null) {
                val pair = 1f.toRawBits().toLong()
                repeat(drawCount / 2) { packed.putLong(pair or (pair shl 32)) }
                if (drawCount and 1 != 0) packed.putFloat(1f)
            } else {
                checkNotNull(rows).forEachRow { packed.putFloat(values[it]) }
            }
        }

        override fun prepareTables(layer: String, vertex: GpuBuffer, vertexOffset: Long, recording: D3D12UploadRecording,
            staging: D3D12TransientMemory, residency: D3D12MeshletResidency,
            candidateLayout: TerrainCandidateLayout): BatchTables? {
            val selected = checkNotNull(rows)
            if (page.layer.name != layer || vertexBuffer !== vertex || vertexOffset != 0L ||
                candidateLayout != TerrainCandidateLayout.ResidentRegions || selected.meshlets == 0) return null
            check(staging.currentUploadRecording === recording && recording.isRecording)
            val meshlets = residency.prepare(recording.context, staging, layout.geometries, layout.descriptors)
            layout.descriptors = meshlets
            recordedTables?.let { if (it.recording === recording && it.descriptors === meshlets) return it }
            staging.retainOriginalDrawRead(selection, selection.borrowForRecording)
            val candidates = page.candidates(layout, meshlets, staging, recording)
            val bytes = masks.size * 12L + drawCount * Float.SIZE_BYTES
            val membership = staging.writeTerrainInput(recording, bytes) { destination ->
                // A moving camera often replaces a selection after just one recording.
                if (recordedTables == null) packMembership(destination)
                else {
                    val packed = packedMembership ?: ByteArray(Math.toIntExact(bytes)).also {
                        packMembership(ByteBuffer.wrap(it))
                        packedMembership = it
                    }
                    destination.put(packed)
                }
            }
            return BatchTables(candidates, meshlets.slice, layout.draws.size, selected.meshlets, meshlets,
                recording, vertexOffset, candidateLayout, membership).also { recordedTables = it }
        }
    }

    internal class Extraction(private val previous: Map<ChunkSectionLayer, List<Batch>> = emptyMap()) {
        private class PageDraws(val previous: Batch?) {
            var count = 0
            var changed: ArrayList<DrawSnapshot>? = null

            fun add(x: Int, y: Int, z: Int, visibility: Float, geometry: D3D12SectionGeometry.LayerUpload,
                vertex: TerrainGeometryAllocations.Allocation, baseVertex: Int) {
                val old = previous?.draws?.getOrNull(count)
                if (old != null && old.geometry === geometry && old.vertexAllocation === vertex &&
                    old.section.x() == x && old.section.y() == y && old.section.z() == z &&
                    old.section.visibility().toRawBits() == visibility.toRawBits()) {
                    changed?.add(old)
                } else {
                    val list = changed ?: ArrayList<DrawSnapshot>(maxOf(count + 1, previous?.drawCount ?: 8)).also {
                        if (count > 0) it.addAll(checkNotNull(previous).draws.subList(0, count))
                        changed = it
                    }
                    list.add(DrawSnapshot(baseVertex, DynamicGpuData.ChunkSectionInfo(x, y, z, visibility), geometry, vertex))
                }
                count++
            }

            fun batch(): Batch = changed?.let { Batch(it.toList()) } ?: checkNotNull(previous).let {
                if (count == it.drawCount) it else Batch(it.draws.take(count))
            }
        }

        private val draws = arrayOfNulls<LinkedHashMap<GpuBuffer, PageDraws>>(ChunkSectionLayer.entries.size)

        fun add(layer: ChunkSectionLayer, x: Int, y: Int, z: Int, visibility: Float,
            geometry: D3D12SectionGeometry.LayerUpload, vertex: TerrainGeometryAllocations.Allocation) {
            val stride = D3D12MeshletBuilder.VERTEX_STRIDE.toLong()
            require(geometry.layer == layer.name && vertex.offset % stride == 0L)
            vertex.requireRange(vertex.buffer, vertex.offset, geometry.vertexBytes.toLong())
            val pages = draws[layer.ordinal] ?: LinkedHashMap<GpuBuffer, PageDraws>().also { draws[layer.ordinal] = it }
            val group = pages.getOrPut(vertex.buffer) {
                PageDraws(previous[layer]?.firstOrNull { it.vertexBuffer === vertex.buffer })
            }
            retainExtractionRead(vertex, DrawPath.MESH)
            group.add(x, y, z, visibility, geometry, vertex, Math.toIntExact(vertex.offset / stride))
        }

        fun batches(): Map<ChunkSectionLayer, List<Batch>> = EnumMap<ChunkSectionLayer, List<Batch>>(
            ChunkSectionLayer::class.java).also { batches ->
            for (layer in ChunkSectionLayer.entries) {
                val pages = draws[layer.ordinal] ?: continue
                batches[layer] = pages.values.map { it.batch() }
            }
        }
    }

    internal data class TerrainBatchFacts(
        val layer: String,
        val drawFacts: List<TerrainDrawFact>,
        val meshletCount: Int,
        val quadsPerMeshlet: Int,
        val primitiveCount: Int,
        val requiredVertexBytes: Long,
    ) {
        init {
            require(layer.isNotEmpty() && drawFacts.isNotEmpty() && meshletCount > 0 &&
                quadsPerMeshlet in setOf(16, 32, 64) && primitiveCount > 0 && requiredVertexBytes > 0L)
            require(drawFacts.sumOf { it.primitiveCount } == primitiveCount)
        }
    }

    internal data class TerrainPreparedFacts(
        val batch: TerrainBatchFacts,
        override val pipeline: Long,
        override val vertexBuffer: Long,
        override val vertexOffset: Long,
        override val bindingHandles: LongArray,
        override val bindingOffsets: LongArray,
        override val bindingLengths: LongArray,
        val meshletDescriptorOffsets: IntArray,
        override val sectionCount: Int,
        override val meshletCount: Int,
        val commandSelections: List<TerrainCommandSelection>,
        val exactReadSet: TerrainExactReadSet,
        val uploadReads: List<TerrainUploadReadFact>,
    ) : D3D12TerrainPreparedFacts {
        init {
            require(pipeline != 0L && vertexBuffer != 0L && vertexOffset >= 0L)
            require(bindingHandles.size == bindingOffsets.size && bindingHandles.size == bindingLengths.size)
            require(bindingHandles.all { it != 0L } && bindingOffsets.all { it >= 0L } && bindingLengths.all { it > 0L })
            require(meshletDescriptorOffsets.size == sectionCount && meshletDescriptorOffsets.all { it >= 0 })
            require(sectionCount == batch.drawFacts.size && meshletCount == batch.meshletCount)
            require(commandSelections.size == sectionCount)
            require(uploadReads.size == bindingHandles.size - 1)
            for (fact in uploadReads) {
                require(fact.preparedBindingIndex in 0 until bindingHandles.lastIndex)
                val read = fact.read
                if (read is D3D12UploadRead.Available) {
                    require(read.bufferHandle == bindingHandles[fact.preparedBindingIndex] &&
                        read.byteOffset == bindingOffsets[fact.preparedBindingIndex] &&
                        read.byteLength == bindingLengths[fact.preparedBindingIndex])
                }
            }
        }

    }

    internal sealed interface TerrainUploadInput {
        data class Uniform(val name: String, val graphicsBindingSlot: Int) : TerrainUploadInput
        data object TerrainGlobals : TerrainUploadInput
        data object TerrainSections : TerrainUploadInput
    }

    internal data class TerrainUploadReadFact(
        val preparedBindingIndex: Int,
        val input: TerrainUploadInput,
        val read: D3D12UploadRead,
    )

    internal data class TerrainGeometryReadFact(
        val commandIndex: Int,
        val allocationGeneration: Long,
        val ownerIdentity: Long,
        val bufferHandle: Long,
        val byteOffset: Long,
        val byteLength: Long,
        val uploadedByteLength: Long,
        val allocationCapacity: Long,
        val baseVertex: Int,
        val indexCount: Int,
        val instanceCount: Int,
        val firstIndex: Int,
        val baseInstance: Int,
        val section: TerrainDrawFact,
    )

    internal data class TerrainMeshletReadFact(
        val commandIndex: Int,
        val generation: Long,
        val bufferHandle: Long,
        val byteOffset: Long,
        val byteLength: Long,
        val descriptorCount: Int,
    )

    internal sealed interface TerrainExactReadSet {
        class Available(geometry: List<TerrainGeometryReadFact>, meshlets: List<TerrainMeshletReadFact>) : TerrainExactReadSet {
            val geometry: List<TerrainGeometryReadFact> = Collections.unmodifiableList(ArrayList(geometry))
            val meshlets: List<TerrainMeshletReadFact> = Collections.unmodifiableList(ArrayList(meshlets))
            init { require(this.geometry.size == this.meshlets.size && this.geometry.isNotEmpty()) }
        }
        data class Unavailable(val reason: Reason, val commandIndex: Int) : TerrainExactReadSet
        enum class Reason { GEOMETRY_OWNER_UNAVAILABLE, GEOMETRY_RANGE_MISMATCH, MESHLET_RANGE_UNAVAILABLE }
    }

    internal data class TerrainCommandSelection(
        val section: TerrainDrawFact,
        val indexCount: Int,
        val instanceCount: Int,
        val firstIndex: Int,
        val baseVertex: Int,
        val baseInstance: Int,
        val visibilityBits: Int,
    )

    private class TerrainOrderedSelection(draws: List<DrawSnapshot>, facts: List<TerrainDrawFact>) :
        AbstractList<TerrainCommandSelection>(), java.util.RandomAccess {
        private val entries = draws.mapIndexed { index, draw ->
            TerrainCommandSelection(facts[index], draw.geometry.indexCount, 1,
                0, draw.baseVertex, index, draw.section.visibility().toRawBits())
        }
        private val structuralHash = entries.hashCode()

        override val size: Int get() = entries.size

        override fun get(index: Int): TerrainCommandSelection = entries[index]

        override fun hashCode(): Int = structuralHash

        override fun equals(other: Any?): Boolean = this === other || entries == other
    }

    internal data class TerrainDrawFact(
        val sectionX: Int,
        val sectionY: Int,
        val sectionZ: Int,
        val layer: String,
        val geometryGeneration: Long,
        val primitiveBase: Int,
        val primitiveCount: Int,
        val quadCount: Int,
    ) {
        init {
            require(layer.isNotEmpty() && geometryGeneration > 0L && primitiveBase >= 0 &&
                primitiveCount > 0 && primitiveCount % 2 == 0 && quadCount > 0 && primitiveCount == quadCount * 2)
        }
    }

    internal data class DrawSnapshot(
        val baseVertex: Int,
        val section: DynamicGpuData.ChunkSectionInfo,
        val geometry: D3D12SectionGeometry.LayerUpload,
        val vertexAllocation: TerrainGeometryAllocations.Allocation,
    )

    internal class Batch internal constructor(draws: List<DrawSnapshot>) : TerrainBatch {
        internal val draws: List<DrawSnapshot> = Collections.unmodifiableList(draws)
        override val vertexBuffer: GpuBuffer get() = draws.first().vertexAllocation.buffer
        internal val geometries: List<D3D12SectionGeometry.LayerUpload>
        internal val layer: String?
        internal val meshletCount: Int?
        override val requiredVertexBytes: Long
        override val drawCount: Int get() = draws.size
        override val quadsPerMeshlet: Int
        private var cachedDrawFacts: List<TerrainDrawFact>? = null
        internal val terrainDrawFacts: List<TerrainDrawFact> get() = synchronized(this) {
            if (primitiveCount == 0) return@synchronized emptyList()
            cachedDrawFacts ?: run {
                var primitiveBase = 0
                Collections.unmodifiableList(draws.map { draw ->
                    val geometry = draw.geometry
                    val primitives = Math.multiplyExact(geometry.quadCount, 2)
                    TerrainDrawFact(draw.section.x(), draw.section.y(), draw.section.z(), geometry.layer,
                        geometry.generation, primitiveBase, primitives, geometry.quadCount).also { primitiveBase += primitives }
                }).also { cachedDrawFacts = it }
            }
        }
        internal val primitiveCount: Int
        internal val facts: TerrainBatchFacts? get() {
            val commonLayer = layer ?: return null
            val total = meshletCount ?: return null
            if (primitiveCount == 0) return null
            return TerrainBatchFacts(commonLayer, terrainDrawFacts, total, quadsPerMeshlet, primitiveCount, requiredVertexBytes)
        }
        private var orderedSelection: List<TerrainCommandSelection>? = null
        private var exactReadSetVertexBuffer: GpuBuffer? = null
        private var exactReadSetVertexOffset = -1L
        private var exactReadSetDescriptorGeneration = 0L
        private var exactReadSetValue: TerrainExactReadSet? = null
        private var descriptors: D3D12MeshletResidency.PreparedDescriptors? = null
        private var recordedTables: BatchTables? = null
        private var packedSections: ByteArray? = null
        private var packedRegionBounds: ByteArray? = null
        private val vertexReads = GeometryReadGroup(draws.map { it.vertexAllocation })
        private var validatedVertexOffset = -1L

        override fun prepareTables(layer: String, vertex: GpuBuffer, vertexOffset: Long, recording: D3D12UploadRecording,
            staging: D3D12TransientMemory, residency: D3D12MeshletResidency,
            candidateLayout: TerrainCandidateLayout): BatchTables? {
            if (this.layer != layer || this.vertexBuffer !== vertex || vertexOffset < 0L) return null
            val count = meshletCount ?: return null
            check(staging.currentUploadRecording === recording && recording.isRecording)
            val meshlets = residency.prepare(recording.context, staging, geometries, descriptors)
            if (meshlets !== descriptors) packedSections = null
            descriptors = meshlets
            recordedTables?.let { if (it.recording === recording && it.descriptors === meshlets &&
                it.vertexOffset == vertexOffset && it.candidateLayout == candidateLayout) return it }
            retainGeometryReads(staging, vertex, vertexOffset)
            val sectionBytes = drawCount * 40L
            val regions = when (candidateLayout) {
                TerrainCandidateLayout.Sections -> null
                TerrainCandidateLayout.Regions -> packedRegionBounds ?: packRegionBounds().also { packedRegionBounds = it }
                TerrainCandidateLayout.ResidentRegions -> return null
            }
            val length = sectionBytes + (regions?.size ?: 0)
            require(length <= Int.MAX_VALUE)
            val sections = staging.writeIntoStagingBlock(length, 256L) { destination ->
                val packed = packedSections
                if (packed != null) {
                    destination.put(packed)
                } else {
                    val table = (if (recordedTables?.descriptors === meshlets) ByteBuffer.allocate(sectionBytes.toInt())
                        else destination).order(ByteOrder.LITTLE_ENDIAN)
                    for ([index, draw] in draws.withIndex()) {
                        table.putInt(draw.baseVertex).putInt(draw.baseVertex / D3D12MeshletBuilder.VERTICES_PER_QUAD)
                        table.putInt(meshlets.residentOffset(draw.geometry)).putInt(draw.geometry.meshlets.size)
                        table.putInt(draw.section.x()).putInt(draw.section.y()).putInt(draw.section.z())
                        table.putFloat(draw.section.visibility()).putInt(index).putInt(if (draw.geometry.bounded) 1 else 0)
                    }
                    if (table !== destination) {
                        packedSections = table.array()
                        destination.put(table.array())
                    }
                }
                if (regions != null) destination.put(regions)
                length
            }.getOrThrow()
            return BatchTables(sections, meshlets.slice, drawCount, count, meshlets, recording, vertexOffset,
                candidateLayout)
                .also { recordedTables = it }
        }

        private fun packRegionBounds(): ByteArray {
            val regionCount = (drawCount + REGION_SECTIONS - 1) / REGION_SECTIONS
            val bounds = ByteBuffer.allocate(regionCount * REGION_BYTES).order(ByteOrder.LITTLE_ENDIAN)
            for (region in 0 until regionCount) {
                val first = region * REGION_SECTIONS
                val end = (first + REGION_SECTIONS).coerceAtMost(drawCount)
                if (end - first < MIN_REGION_SECTIONS) continue
                val origin = draws[first].section
                var minX = origin.x()
                var minY = origin.y()
                var minZ = origin.z()
                var maxX = minX
                var maxY = minY
                var maxZ = minZ
                var bounded = true
                for (index in first until end) {
                    val draw = draws[index]
                    if (!draw.geometry.bounded) {
                        bounded = false
                        break
                    }
                    val section = draw.section
                    minX = minOf(minX, section.x())
                    minY = minOf(minY, section.y())
                    minZ = minOf(minZ, section.z())
                    maxX = maxOf(maxX, section.x())
                    maxY = maxOf(maxY, section.y())
                    maxZ = maxOf(maxZ, section.z())
                }
                if (!bounded) continue
                bounds.position(region * REGION_BYTES)
                bounds.putInt(minX).putInt(minY).putInt(minZ).putInt(1)
                bounds.putInt(maxX).putInt(maxY).putInt(maxZ).putInt(0)
            }
            return bounds.array()
        }
        internal val commandSelections: List<TerrainCommandSelection>
            get() = synchronized(this) {
                orderedSelection ?: TerrainOrderedSelection(draws, terrainDrawFacts).also { orderedSelection = it }
            }

        internal fun exactReadSet(vertexBuffer: GpuBuffer, vertexOffset: Long,
            descriptors: D3D12MeshletResidency.PreparedDescriptors): TerrainExactReadSet = synchronized(this) {
            exactReadSetValue?.takeIf { exactReadSetVertexBuffer === vertexBuffer &&
                exactReadSetVertexOffset == vertexOffset && exactReadSetDescriptorGeneration == descriptors.generation
            }?.let { return@synchronized it }
            val geometry = draws.mapIndexed { index, draw ->
                val allocation = draw.vertexAllocation
                val offset = Math.addExact(vertexOffset,
                    Math.multiplyExact(draw.baseVertex.toLong(), D3D12MeshletBuilder.VERTEX_STRIDE.toLong()))
                try {
                    allocation.requireRange(vertexBuffer, offset, draw.geometry.vertexBytes.toLong())
                } catch (failure: TerrainGeometryReadFailure.RangeMismatch) {
                    return@synchronized TerrainExactReadSet.Unavailable(TerrainExactReadSet.Reason.GEOMETRY_RANGE_MISMATCH, index)
                }
                val buffer = allocation.buffer as? D3D12GpuBuffer
                    ?: return@synchronized TerrainExactReadSet.Unavailable(TerrainExactReadSet.Reason.GEOMETRY_OWNER_UNAVAILABLE, index)
                TerrainGeometryReadFact(index, allocation.generation, allocation.owner.identity,
                    buffer.handle(), offset, draw.geometry.vertexBytes.toLong(), allocation.byteLength,
                    allocation.capacity, draw.baseVertex, draw.geometry.indexCount, 1, 0, index,
                    terrainDrawFacts[index])
            }
            val meshlets = draws.mapIndexed { index, draw ->
                val range = descriptors.range(draw.geometry)
                    ?: return@synchronized TerrainExactReadSet.Unavailable(TerrainExactReadSet.Reason.MESHLET_RANGE_UNAVAILABLE, index)
                if (descriptors.generation <= 0L || range.descriptorOffset < 0 ||
                    range.descriptorCount != draw.geometry.meshlets.size || range.byteLength <= 0L ||
                    range.byteOffset > descriptors.buffer.size() || range.byteLength > descriptors.buffer.size() - range.byteOffset) {
                    return@synchronized TerrainExactReadSet.Unavailable(TerrainExactReadSet.Reason.MESHLET_RANGE_UNAVAILABLE, index)
                }
                TerrainMeshletReadFact(index, descriptors.generation, descriptors.buffer.handle(),
                    range.byteOffset, range.byteLength, range.descriptorCount)
            }
            TerrainExactReadSet.Available(geometry, meshlets).also {
                exactReadSetVertexBuffer = vertexBuffer
                exactReadSetVertexOffset = vertexOffset
                exactReadSetDescriptorGeneration = descriptors.generation
                exactReadSetValue = it
            }
        }

        private fun retainGeometryReads(staging: D3D12TransientMemory, vertexBuffer: GpuBuffer, vertexOffset: Long) {
            if (validatedVertexOffset != vertexOffset) {
                for (draw in draws) {
                    val offset = Math.addExact(vertexOffset,
                        Math.multiplyExact(draw.baseVertex.toLong(), D3D12MeshletBuilder.VERTEX_STRIDE.toLong()))
                    draw.vertexAllocation.requireRange(vertexBuffer, offset, draw.geometry.vertexBytes.toLong())
                }
                validatedVertexOffset = vertexOffset
            }
            staging.retainOriginalDrawRead(vertexReads, vertexReads::acquire)
        }

        init {
            val uniqueGeometries = ReferenceLinkedOpenHashSet<D3D12SectionGeometry.LayerUpload>(draws.size)
            var commonLayer = draws.firstOrNull()?.geometry?.layer
            var maximumQuads = 0
            var meshletTotal = 0L
            var vertexBytes = 0L
            var valid = drawCount <= 65535 * 64
            var primitiveBase = 0
            for (draw in draws) {
                val geometry = draw.geometry
                if (uniqueGeometries.add(geometry)) {
                    maximumQuads = maxOf(maximumQuads, geometry.maximumMeshletQuads)
                }
                if (geometry.layer != commonLayer) commonLayer = null
                val count = geometry.meshlets.size
                val quadCount = geometry.quadCount
                val primitiveCountForDraw = Math.multiplyExact(quadCount, 2)
                primitiveBase = Math.addExact(primitiveBase, primitiveCountForDraw)
                meshletTotal += count
                vertexBytes = maxOf(vertexBytes,
                    draw.baseVertex.toLong() * D3D12MeshletBuilder.VERTEX_STRIDE + geometry.vertexBytes)
                if (count == 0 || count > 65535 * 64 || draw.baseVertex < 0) valid = false
            }
            geometries = D3D12MeshletResidency.Selection(uniqueGeometries)
            layer = commonLayer
            meshletCount = if (valid && meshletTotal <= (Int.MAX_VALUE - 32L - drawCount * 32L) / 8L)
                meshletTotal.toInt() else null
            requiredVertexBytes = vertexBytes
            quadsPerMeshlet = when { maximumQuads > 32 -> 64; maximumQuads > 16 -> 32; else -> 16 }
            if (primitiveBase <= 0) valid = false
            primitiveCount = if (valid) primitiveBase else 0
        }

    }

    internal class BatchTables(val sections: GpuBufferSlice, val meshlets: GpuBufferSlice, val sectionCount: Int,
                      val meshletCount: Int, val descriptors: D3D12MeshletResidency.PreparedDescriptors,
                      val recording: D3D12UploadRecording, val vertexOffset: Long,
                      val candidateLayout: TerrainCandidateLayout, val membership: GpuBufferSlice? = null)

    private enum class DrawPath { MESH, INDEXED }
    internal class ExtractionRead(val lease: TerrainGeometryAllocations.ReadLease, var frame: Long, var indexedFrame: Long)

    private var extractionReads = ArrayList<ExtractionRead>()
    private var extractionFrame = 0L
    // Only the collector may discard a selection while its list of retained ranges is still growing.
    private var extractionThread: Thread? = null
    private var previousResident: ResidentExtraction? = null
    private var nextResident: ResidentExtraction? = null
    private val bufferReads = IdentityHashMap<GpuBuffer, MutableList<TerrainGeometryAllocations.Allocation>>()
    private val readGroups = IdentityHashMap<GpuBuffer, GeometryReadGroup>()

    private class GeometryReadGroup(private val allocations: List<TerrainGeometryAllocations.Allocation>) {
        private val owner = allocations.firstOrNull()?.owner
        private val mixed = if (allocations.any { it.owner !== owner }) allocations.groupBy { it.owner } else null

        fun acquire(): AutoCloseable {
            val byOwner = mixed ?: return checkNotNull(owner).retainGroup(allocations)
            val leases = ArrayList<AutoCloseable>(byOwner.size)
            try {
                for ([owner, group] in byOwner) leases += owner.retainGroup(group)
            } catch (failure: Throwable) {
                for (lease in leases) lease.close()
                throw failure
            }
            return AutoCloseable { for (lease in leases) lease.close() }
        }
    }

    @Synchronized
    fun beginExtraction() {
        check(extractionThread == null) { "Terrain extraction is already active" }
        extractionThread = Thread.currentThread()
        extractionFrame++
        bufferReads.clear()
        readGroups.clear()
    }

    fun finishExtraction() {
        val retired: ResidentExtraction?
        val unused = synchronized(this) {
            if (extractionThread == null) return
            check(extractionThread === Thread.currentThread())
            extractionThread = null
            retired = previousResident?.takeUnless { it === nextResident }
            previousResident = nextResident
            nextResident = null
            var stale: ArrayList<TerrainGeometryAllocations.ReadLease>? = null
            var retained = 0
            for (index in extractionReads.indices) {
                val read = extractionReads[index]
                if (read.frame == extractionFrame) {
                    if (retained != index) extractionReads[retained] = read
                    retained++
                } else {
                    read.lease.allocation.extractionRead = null
                    val leases = stale ?: ArrayList<TerrainGeometryAllocations.ReadLease>().also { stale = it }
                    leases += read.lease
                }
            }
            if (stale != null) extractionReads.subList(retained, extractionReads.size).clear()
            stale
        }
        retired?.release()
        if (unused != null) for (lease in unused) lease.close()
    }

    fun clearExtractionReads() {
        val previous: ResidentExtraction?
        val pending: ResidentExtraction?
        val reads = synchronized(this) {
            check(extractionThread == null || extractionThread === Thread.currentThread())
            extractionThread = null
            previous = previousResident
            pending = nextResident
            previousResident = null
            nextResident = null
            extractionReads.also {
                extractionReads = ArrayList()
                for (read in it) read.lease.allocation.extractionRead = null
                bufferReads.clear()
                readGroups.clear()
            }
        }
        previous?.release()
        if (pending !== previous) pending?.release()
        for (read in reads) read.lease.close()
    }

    internal fun retainExtractionReads(allocations: List<TerrainGeometryAllocations.Allocation>) {
        for (allocation in allocations) retainExtractionRead(allocation, DrawPath.INDEXED)
    }

    private fun retainExtractionRead(allocation: TerrainGeometryAllocations.Allocation, path: DrawPath) {
        val frame = synchronized(this) {
            check(extractionThread === Thread.currentThread()) { "Terrain extraction is not active" }
            allocation.extractionRead?.let { read ->
                registerExtractionRead(read, path)
                return
            }
            extractionFrame
        }
        val lease = allocation.retainRead()
        var adopted = false
        try {
            synchronized(this) {
                check(extractionThread === Thread.currentThread() && frame == extractionFrame) {
                    "Terrain extraction ended while acquiring a read"
                }
                allocation.extractionRead?.let { read ->
                    registerExtractionRead(read, path)
                    return
                }
                val read = ExtractionRead(lease, frame, frame - 1L)
                registerExtractionRead(read, path)
                extractionReads += read
                allocation.extractionRead = read
                adopted = true
            }
        } finally {
            if (!adopted) lease.close()
        }
    }

    private fun registerExtractionRead(read: ExtractionRead, path: DrawPath) {
        read.frame = extractionFrame
        if (path == DrawPath.MESH || read.indexedFrame == extractionFrame) return
        val allocation = read.lease.allocation
        bufferReads.getOrPut(allocation.buffer) { ArrayList() } += allocation
        readGroups.remove(allocation.buffer)
        read.indexedFrame = extractionFrame
    }

    fun retainOriginalDrawReads(staging: D3D12TransientMemory, vertexBuffer: GpuBuffer?, indexBuffer: GpuBuffer?) {
        vertexBuffer?.let { transferReadGroup(staging, it) }
        if (indexBuffer != null && indexBuffer !== vertexBuffer) transferReadGroup(staging, indexBuffer)
    }

    private fun transferReadGroup(staging: D3D12TransientMemory, buffer: GpuBuffer) {
        val group = synchronized(this) {
            readGroups[buffer] ?: bufferReads[buffer]?.let { allocations ->
                GeometryReadGroup(allocations.toList()).also { readGroups[buffer] = it }
            }
        } ?: return
        staging.retainOriginalDrawRead(group, group::acquire)
    }
}
