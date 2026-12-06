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
import it.unimi.dsi.fastutil.objects.ReferenceLinkedOpenHashSet
import io.github.dxegp.d3d12.resource.D3D12TransientMemory
import io.github.dxegp.d3d12.resource.D3D12GpuBuffer
import io.github.dxegp.d3d12.resource.D3D12UploadRead
import io.github.dxegp.d3d12.resource.D3D12UploadRecording
import io.github.dxegp.d3d12.command.D3D12TerrainPreparedFacts
import io.github.dxegp.d3d12.command.D3D12TerrainBatch
import io.github.dxegp.d3d12.ffi.MCDR_ABI.TerrainCandidateLayout

object D3D12MeshDrawCapture {
    private const val REGION_SECTIONS = 64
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
        fun prepareTables(layer: String, vertex: GpuBuffer, vertexOffset: Long, ctx: Long,
            staging: D3D12TransientMemory, residency: D3D12MeshletResidency,
            candidateLayout: TerrainCandidateLayout): BatchTables?
    }

    internal class ResidentExtraction {
        private val pages = LinkedHashMap<D3D12TerrainRegionPage, ResidentBatch>()

        fun add(page: D3D12TerrainRegionPage, allocation: TerrainGeometryAllocations.Allocation, fade: Float): Boolean {
            val batch = pages[page] ?: ResidentBatch(page, page.snapshot() ?: return false).also { pages[page] = it }
            return batch.add(allocation, fade)
        }

        fun batches(): Map<ChunkSectionLayer, List<TerrainBatch>> =
            pages.values.filter { it.drawCount > 0 }.groupBy { it.page.layer }
    }

    private class ResidentBatch(val page: D3D12TerrainRegionPage, private val layout: D3D12TerrainRegionPage.Layout) :
        TerrainBatch {
        private val meshletCapacity = (Int.MAX_VALUE - 32L - layout.draws.size * 32L) / 8L
        override val vertexBuffer: GpuBuffer get() = layout.draws.first().vertexAllocation.buffer
        override val drawCount: Int get() = vertices.size
        override val quadsPerMeshlet: Int get() = when {
            maximumQuads > 32 -> 64
            maximumQuads > 16 -> 32
            else -> 16
        }
        private val masks = LongArray(layout.bounds.size)
        private val fades = FloatArray(layout.draws.size)
        private val vertices = ArrayList<TerrainGeometryAllocations.Allocation>()
        private val vertexReads by lazy(LazyThreadSafetyMode.NONE) { GeometryReadGroup(vertices) }
        private var totalMeshlets = 0
        private var maximumQuads = 0
        private var recordedTables: BatchTables? = null
        override var requiredVertexBytes = 0L
            private set

        fun add(allocation: TerrainGeometryAllocations.Allocation, fade: Float): Boolean {
            val index = layout.drawIndices.getInt(allocation)
            if (index < 0) return false
            val region = layout.regionIndices[index]
            val bit = 1L shl (index - layout.bounds[region].first)
            if (masks[region] and bit != 0L) return true
            val draw = layout.draws[index]
            val meshlets = draw.geometry.meshlets.size
            if (meshlets > meshletCapacity - totalMeshlets) return false
            retainExtractionRead(allocation, DrawPath.MESH)
            vertices += allocation
            masks[region] = masks[region] or bit
            fades[index] = fade
            totalMeshlets += meshlets
            maximumQuads = maxOf(maximumQuads, draw.geometry.maximumMeshletQuads)
            requiredVertexBytes = maxOf(requiredVertexBytes, allocation.offset + draw.geometry.vertexBytes)
            return true
        }

        override fun prepareTables(layer: String, vertex: GpuBuffer, vertexOffset: Long, ctx: Long,
            staging: D3D12TransientMemory, residency: D3D12MeshletResidency,
            candidateLayout: TerrainCandidateLayout): BatchTables? {
            if (page.layer.name != layer || vertexBuffer !== vertex || vertexOffset != 0L ||
                candidateLayout != TerrainCandidateLayout.ResidentRegions || totalMeshlets == 0) return null
            val recording = staging.currentUploadRecording
            check(recording.context == ctx)
            val meshlets = residency.prepare(ctx, staging, layout.geometries, layout.descriptors)
            layout.descriptors = meshlets
            recordedTables?.let { if (it.recording === recording && it.descriptors === meshlets) return it }
            staging.retainOriginalDrawRead(vertexReads, vertexReads::acquire)
            val candidates = page.candidates(layout, meshlets, staging)
            val bytes = masks.size * 12L + drawCount * 4L
            val membership = staging.writeIntoStagingBlock(bytes, 256L, D3D12GpuBuffer.USAGE_TERRAIN_RAW_SRV) { destination ->
                destination.order(ByteOrder.LITTLE_ENDIAN)
                var fadeStart = 0
                for (mask in masks) {
                    destination.putInt(mask.toInt()).putInt((mask ushr 32).toInt()).putInt(fadeStart)
                    fadeStart += mask.countOneBits()
                }
                for ([index, mask] in masks.withIndex()) {
                    var active = mask
                    val first = layout.bounds[index].first
                    while (active != 0L) {
                        destination.putFloat(fades[first + active.countTrailingZeroBits()])
                        active = active and (active - 1L)
                    }
                }
                bytes
            }.getOrThrow().first
            return BatchTables(candidates, meshlets.buffer.slice(), layout.draws.size, totalMeshlets, meshlets,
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

        override fun prepareTables(layer: String, vertex: GpuBuffer, vertexOffset: Long, ctx: Long,
            staging: D3D12TransientMemory, residency: D3D12MeshletResidency,
            candidateLayout: TerrainCandidateLayout): BatchTables? {
            if (this.layer != layer || this.vertexBuffer !== vertex || vertexOffset < 0L) return null
            val count = meshletCount ?: return null
            val recording = staging.currentUploadRecording
            check(recording.context == ctx)
            val meshlets = residency.prepare(ctx, staging, geometries, descriptors)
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
                        table.putInt(meshlets.offset(draw.geometry)).putInt(draw.geometry.meshlets.size)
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
            }.getOrThrow().first
            return BatchTables(sections, meshlets.buffer.slice(), drawCount, count, meshlets, recording, vertexOffset,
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
            geometries = uniqueGeometries.toList()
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
    private var extractionActive = false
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
        check(!extractionActive) { "Terrain extraction is already active" }
        extractionActive = true
        extractionFrame++
        bufferReads.clear()
        readGroups.clear()
    }

    fun finishExtraction() {
        val unused = synchronized(this) {
            if (!extractionActive) return
            extractionActive = false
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
        if (unused != null) for (lease in unused) lease.close()
    }

    fun clearExtractionReads() {
        val reads = synchronized(this) {
            extractionActive = false
            extractionReads.also {
                extractionReads = ArrayList()
                for (read in it) read.lease.allocation.extractionRead = null
                bufferReads.clear()
                readGroups.clear()
            }
        }
        for (read in reads) read.lease.close()
    }

    internal fun retainExtractionReads(allocations: List<TerrainGeometryAllocations.Allocation>) {
        for (allocation in allocations) retainExtractionRead(allocation, DrawPath.INDEXED)
    }

    private fun retainExtractionRead(allocation: TerrainGeometryAllocations.Allocation, path: DrawPath) {
        val frame = synchronized(this) {
            check(extractionActive) { "Terrain extraction is not active" }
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
                check(extractionActive && frame == extractionFrame) { "Terrain extraction ended while acquiring a read" }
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
