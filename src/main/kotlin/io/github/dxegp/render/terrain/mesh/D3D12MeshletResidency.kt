package io.github.dxegp.render.terrain.mesh

import com.mojang.renderpearl.api.buffers.GpuBuffer
import io.github.dxegp.d3d12.ffi.MCDR_ABI
import io.github.dxegp.d3d12.resource.D3D12GpuBuffer
import io.github.dxegp.d3d12.resource.D3D12TransientMemory
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap
import it.unimi.dsi.fastutil.objects.ReferenceLinkedOpenHashSet
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicLong

class D3D12MeshletResidency : AutoCloseable {
    internal data class DescriptorRange(val descriptorOffset: Int, val descriptorCount: Int) {
        val byteOffset: Long get() = descriptorOffset.toLong() * D3D12MeshletBuilder.MESHLET_DESC_BYTES
        val byteLength: Long get() = descriptorCount.toLong() * D3D12MeshletBuilder.MESHLET_DESC_BYTES
    }

    // A prefix copy preserves every offset. Only a repack starts a new offset epoch.
    internal data class DescriptorLocation(val offsetEpoch: Long, val offset: Int)

    /** Entries come from the immutable, identity-distinct geometry set of a page or batch. */
    internal class Selection private constructor(private val rows: Array<D3D12SectionGeometry.LayerUpload>) :
        AbstractList<D3D12SectionGeometry.LayerUpload>(), RandomAccess {
        constructor(source: Set<D3D12SectionGeometry.LayerUpload>) : this(source.toTypedArray())
        constructor(unique: List<D3D12MeshDrawCapture.DrawSnapshot>) : this(Array(unique.size) { unique[it].geometry })

        override val size get() = rows.size
        override fun get(index: Int) = rows[index]
    }

    internal class PreparedDescriptors(
        val buffer: D3D12GpuBuffer,
        val generation: Long,
        val offsetEpoch: Long,
        val selection: Selection,
        private val offsets: IntArray,
    ) {
        val slice = buffer.slice()

        // Only arbitrary membership queries and a concurrent change of residency need an inverse index.
        private val index by lazy {
            val result = Reference2IntOpenHashMap<D3D12SectionGeometry.LayerUpload>(selection.size)
            result.defaultReturnValue(MISSING_DESCRIPTOR)
            for (row in selection.indices) result.put(selection[row], offsets[row])
            result
        }

        fun rebind(target: D3D12GpuBuffer, identity: Long) =
            PreparedDescriptors(target, identity, offsetEpoch, selection, offsets)

        fun residentOffset(geometry: D3D12SectionGeometry.LayerUpload, row: Int = -1): Int {
            if (row in selection.indices && selection[row] === geometry) return offsets[row]
            val hint = geometry.descriptorLocation
            return if (hint != null && hint.offsetEpoch == offsetEpoch) hint.offset else offset(geometry)
        }

        fun offset(geometry: D3D12SectionGeometry.LayerUpload): Int = index.getInt(geometry).also {
            check(it >= 0) { "Terrain geometry missing from descriptor batch" }
        }

        fun range(geometry: D3D12SectionGeometry.LayerUpload): DescriptorRange? {
            val offset = index.getInt(geometry)
            return if (offset >= 0) DescriptorRange(offset, geometry.meshlets.size) else null
        }
    }

    private class MeshletBufferGeneration(capacity: Long, previousEpoch: Long? = null) : AutoCloseable {
        val identity = nextGeneration.incrementAndGet().also { check(it > 0L) }
        val offsetEpoch = previousEpoch ?: identity
        val buffer = D3D12GpuBuffer(
            GpuBuffer.USAGE_COPY_SRC or GpuBuffer.USAGE_COPY_DST or D3D12GpuBuffer.USAGE_TERRAIN_RAW_SRV,
            capacity, "terrain meshlet descriptors")
        private var reads = 0
        private var retired = false
        private var closed = false

        private class ReadLease(private val generation: MeshletBufferGeneration) : AutoCloseable {
            private var closed = false

            @Synchronized
            override fun close() {
                if (closed) return
                closed = true
                generation.releaseRead()
            }
        }

        fun retainRead(staging: D3D12TransientMemory) {
            staging.retainOriginalDrawRead(this) {
                synchronized(this) {
                    check(!retired && !closed) { "Terrain meshlet descriptor generation is retired" }
                    val lease = ReadLease(this)
                    reads = Math.incrementExact(reads)
                    lease
                }
            }
        }

        @Synchronized
        private fun releaseRead() {
            check(reads > 0) { "Terrain meshlet descriptor read lease was released twice" }
            reads--
            closeRetiredBuffer()
        }

        @Synchronized
        override fun close() {
            retired = true
            closeRetiredBuffer()
        }

        private fun closeRetiredBuffer() {
            if (retired && reads == 0 && !closed) {
                closed = true
                buffer.close()
            }
        }
    }

    private var offsets = WeakHashMap<D3D12SectionGeometry.LayerUpload, DescriptorLocation>()
    private var generation: MeshletBufferGeneration? = null
    private var used = 0
    private var closed = false

    @Synchronized
    internal fun prepare(ctx: Long, staging: D3D12TransientMemory,
                         geometries: List<D3D12SectionGeometry.LayerUpload>, cached: PreparedDescriptors? = null): PreparedDescriptors {
        check(!closed) { "Terrain meshlet residency is closed" }
        val current = generation
        if (current != null && cached != null && cached.selection === geometries &&
            cached.offsetEpoch == current.offsetEpoch) {
            current.retainRead(staging)
            return if (cached.generation == current.identity) cached else cached.rebind(current.buffer, current.identity)
        }
        val selection = geometries as? Selection ?: Selection(ReferenceLinkedOpenHashSet(geometries))
        val locations = IntArray(selection.size)
        var missing: ArrayList<D3D12SectionGeometry.LayerUpload>? = null
        var needed = 0L
        val offsetEpoch = current?.offsetEpoch ?: 0L
        for (row in selection.indices) {
            val geometry = selection[row]
            val hint = geometry.descriptorLocation
            val location = when {
                hint != null && hint.offsetEpoch == offsetEpoch -> hint
                current == null -> null
                else -> offsets[geometry]?.also { geometry.descriptorLocation = it }
            }
            if (location != null) {
                locations[row] = location.offset
            } else {
                val additions = missing ?: ArrayList<D3D12SectionGeometry.LayerUpload>().also { missing = it }
                additions.add(geometry)
                val offset = used + needed
                needed += descriptorBytes(geometry)
                require(needed <= MAX_ATLAS_BYTES) { "Terrain meshlet atlas exceeds 2 GB" }
                locations[row] = (offset / D3D12MeshletBuilder.MESHLET_DESC_BYTES).toInt()
            }
        }
        val required = used + needed
        if (current != null && required <= current.buffer.size()) {
            val prepared = PreparedDescriptors(current.buffer, current.identity, current.offsetEpoch, selection, locations)
            current.retainRead(staging)
            if (missing != null) append(ctx, staging, current, missing, needed)
            return prepared
        }

        val additions = missing ?: emptyList()
        if (current != null && required <= MAX_ATLAS_BYTES && shouldGrow(current.buffer.size(), needed)) {
            val replacement = MeshletBufferGeneration(atlasCapacity(required), current.offsetEpoch)
            val prepared = try {
                val descriptors = PreparedDescriptors(replacement.buffer, replacement.identity, replacement.offsetEpoch,
                    selection, locations)
                current.retainRead(staging)
                replacement.retainRead(staging)
                if (used > 0) {
                    check(MCDR_ABI.D3D12CopyBufferChecked(ctx, current.buffer.handle(), 0L,
                        replacement.buffer.handle(), 0L, used.toLong())) {
                        "Terrain meshlet atlas copy failed: ${MCDR_ABI.D3D12LastError()}"
                    }
                }
                append(ctx, staging, replacement, additions, needed)
                descriptors
            } catch (failure: Throwable) {
                replacement.close()
                throw failure
            }
            generation = replacement
            current.close()
            return prepared
        }
        return repack(ctx, staging, additions, needed, selection, locations)
    }

    private fun shouldGrow(capacity: Long, needed: Long): Boolean {
        if (capacity < COMPACTION_THRESHOLD || needed > capacity / 2) return true
        var bytes = needed
        for (geometry in offsets.keys) {
            bytes += descriptorBytes(geometry)
            if (bytes > capacity / 2) return true
        }
        return false
    }

    private fun repack(ctx: Long, staging: D3D12TransientMemory, additions: List<D3D12SectionGeometry.LayerUpload>,
        needed: Long, selection: Selection, locations: IntArray): PreparedDescriptors {
        val previous = generation
        val live = ArrayList<D3D12SectionGeometry.LayerUpload>(offsets.size + additions.size)
        live.addAll(offsets.keys)
        val bytes = live.sumOf { descriptorBytes(it).toLong() } + needed
        require(bytes <= MAX_ATLAS_BYTES) { "Terrain meshlet atlas exceeds 2 GB" }
        live.addAll(additions)
        val capacity = if (previous == null) atlasCapacity(bytes)
            else maxOf(COMPACTION_THRESHOLD, atlasCapacity(minOf(bytes * 2L, MAX_ATLAS_BYTES)))
        val candidateOffsets = WeakHashMap<D3D12SectionGeometry.LayerUpload, DescriptorLocation>(live.size)
        val replacement = MeshletBufferGeneration(capacity)
        val prepared = try {
            var nextOffset = 0
            for (geometry in live) {
                candidateOffsets[geometry] = DescriptorLocation(replacement.offsetEpoch, nextOffset)
                nextOffset += geometry.meshlets.size
            }
            for (row in selection.indices) locations[row] = candidateOffsets.getValue(selection[row]).offset
            val descriptors = PreparedDescriptors(replacement.buffer, replacement.identity, replacement.offsetEpoch,
                selection, locations)
            replacement.retainRead(staging)
            upload(ctx, staging, replacement.buffer, 0, live, bytes)
            descriptors
        } catch (failure: Throwable) {
            replacement.close()
            throw failure
        }
        generation = replacement
        offsets = candidateOffsets
        used = bytes.toInt()
        for (index in live.indices) {
            val geometry = live[index]
            geometry.descriptorLocation = candidateOffsets.getValue(geometry)
        }
        previous?.close()
        return prepared
    }

    private fun append(ctx: Long, staging: D3D12TransientMemory, current: MeshletBufferGeneration,
        additions: List<D3D12SectionGeometry.LayerUpload>, needed: Long) {
        require(used.toLong() + needed <= MAX_ATLAS_BYTES)
        var candidateUsed = used
        try {
            // Prepare the weak entries before recording so allocation failures leave the upload unpublished.
            for (geometry in additions) {
                val location = DescriptorLocation(current.offsetEpoch, candidateUsed / D3D12MeshletBuilder.MESHLET_DESC_BYTES)
                offsets[geometry] = location
                candidateUsed += descriptorBytes(geometry)
            }
            upload(ctx, staging, current.buffer, used, additions, needed)
        } catch (failure: Throwable) {
            for (index in additions.indices) offsets.remove(additions[index])
            throw failure
        }
        used = candidateUsed
        for (index in additions.indices) {
            val geometry = additions[index]
            geometry.descriptorLocation = offsets.getValue(geometry)
        }
    }

    private fun descriptorBytes(geometry: D3D12SectionGeometry.LayerUpload): Int =
        Math.multiplyExact(geometry.meshlets.size, D3D12MeshletBuilder.MESHLET_DESC_BYTES)

    private fun upload(ctx: Long, staging: D3D12TransientMemory,
                       target: D3D12GpuBuffer, targetOffset: Int,
                       geometries: List<D3D12SectionGeometry.LayerUpload>, bytes: Long) {
        if (bytes == 0L) return
        require(targetOffset >= 0 && bytes <= target.size() - targetOffset)
        val source = staging.writeIntoStagingBlock(bytes, 16L) { destination ->
            for (index in geometries.indices) geometries[index].descriptors.writeTo(destination)
            check(destination.position().toLong() == bytes) { "Incomplete terrain descriptor upload" }
            bytes
        }.getOrThrow()
        check(MCDR_ABI.D3D12CopyBufferChecked(ctx,
            (source.buffer() as D3D12GpuBuffer).handle(), source.offset(),
            target.handle(), targetOffset.toLong(), bytes)) {
            "Terrain meshlet descriptor upload failed: ${MCDR_ABI.D3D12LastError()}"
        }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        generation?.close()
        generation = null
        offsets.clear()
        used = 0
    }

    private companion object {
        const val COMPACTION_THRESHOLD = 8L * 1024L * 1024L
        const val MAX_ATLAS_BYTES = Int.MAX_VALUE - 15L
        const val MISSING_DESCRIPTOR = -1
        val nextGeneration = AtomicLong()

        fun atlasCapacity(required: Long): Long {
            var capacity = 1024L * 1024L
            while (capacity < required) capacity *= 2L
            return minOf(capacity, MAX_ATLAS_BYTES)
        }
    }
}
