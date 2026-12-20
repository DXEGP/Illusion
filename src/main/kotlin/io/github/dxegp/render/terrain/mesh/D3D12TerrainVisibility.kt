package io.github.dxegp.render.terrain.mesh

import it.unimi.dsi.fastutil.objects.ObjectArrayList
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import net.minecraft.client.renderer.chunk.CompiledSectionMesh
import net.minecraft.client.renderer.chunk.SectionMesh
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher.RenderSection
import java.util.IdentityHashMap

/** The dispatcher lock protects page publication. Section mesh replacement and fade are sampled separately. */
internal class D3D12TerrainVisibility(sectionCapacity: Int) {
    private var generation: TerrainSectionUploads? = null
    private var revision = 0L
    private var ordered = false
    private var cacheable = false
    private var count = 0
    private var sections = arrayOfNulls<RenderSection>(0)
    private var meshes = arrayOfNulls<SectionMesh>(0)
    private var renderable = BooleanArray(0)
    private var nodes = LongArray(0)
    private var fades = FloatArray(0)
    private var fading = IntArray(0)
    private var firstRow = IntArray(1)
    private var selectedRows = LongArray(0)
    private var rowCount = 0
    private val indexed = ObjectArrayList<RenderSection>()
    private var selectedCustomIndices = 0
    private val captured = IdentityHashMap<SectionMesh, Int>()
    private val candidates = arrayOfNulls<SectionCandidates>(sectionCapacity)
    private val activeSlots = IntArray(sectionCapacity)
    private var cachedCount = 0
    private val exposureRevisions = LongArray(ChunkSectionLayer.entries.size)
    private val indexRevisions = LongArray(ChunkSectionLayer.entries.size)
    private val exposureChangedAt = LongArray(ChunkSectionLayer.entries.size)
    private val indexChangedAt = LongArray(ChunkSectionLayer.entries.size)
    private var collection = 0L
    private var selection = D3D12MeshDrawCapture.ResidentExtraction()

    val batches get() = selection.batches()

    fun isCaptured(mesh: SectionMesh, layer: ChunkSectionLayer): Boolean =
        (captured[mesh] ?: 0) and (1 shl layer.ordinal) != 0

    fun collect(dispatcher: TerrainGeometryAllocations.Dispatcher, visible: ObjectArrayList<RenderSection>,
        now: Long, fadeDuration: Long, respectTranslucentOrder: Boolean): ObjectArrayList<RenderSection> {
        val current = dispatcher.residentRevision
        val sameGeneration = generation === dispatcher.uploads && ordered == respectTranslucentOrder
        if (sameGeneration && cacheable && count == visible.size &&
            (revision == current || hasUnchangedBindings(dispatcher)) && reuseSelection(visible, now, fadeDuration)) {
            revision = current
            return indexed
        }

        if (!sameGeneration && cachedCount != 0) {
            candidates.fill(null)
            cachedCount = 0
        }
        generation = dispatcher.uploads
        revision = current
        ordered = respectTranslucentOrder
        beginSelection(dispatcher, visible.size)
        collectSections(dispatcher, visible, now, fadeDuration)
        val overBudget = cachedCount > count * 2L + 64L
        if (overBudget || (collection and 15L) == 0L) {
            val oldest = if (overBudget) collection else collection - 15L
            var kept = 0
            for (index in 0 until cachedCount) {
                val slot = activeSlots[index]
                if (checkNotNull(candidates[slot]).lastCollection < oldest) candidates[slot] = null
                else activeSlots[kept++] = slot
            }
            cachedCount = kept
        }
        // Acquire new ranges while copyLock still protects the allocations used to build the selection.
        selection.batches()
        return indexed
    }

    private fun beginSelection(dispatcher: TerrainGeometryAllocations.Dispatcher, size: Int) {
        collection++
        for (layer in ChunkSectionLayer.entries) {
            val ordinal = layer.ordinal
            val exposure = dispatcher.indexedExposureRevision(layer)
            if (exposureRevisions[ordinal] != exposure) {
                exposureRevisions[ordinal] = exposure
                exposureChangedAt[ordinal] = collection
            }
            val index = dispatcher.indexRevision(layer)
            if (indexRevisions[ordinal] != index) {
                indexRevisions[ordinal] = index
                indexChangedAt[ordinal] = collection
            }
        }
        selectedCustomIndices = 0
        indexed.clear()
        if (captured.isNotEmpty()) captured.clear()
        selection = D3D12MeshDrawCapture.ResidentExtraction(selection)
        if (size > meshes.size) {
            val capacity = maxOf(size, meshes.size + meshes.size / 2)
            sections = arrayOfNulls(capacity)
            meshes = arrayOfNulls(capacity)
            renderable = BooleanArray(capacity)
            nodes = LongArray(capacity)
            fades = FloatArray(capacity)
            fading = IntArray(capacity)
            firstRow = IntArray(capacity + 1)
            selectedRows = LongArray(Math.multiplyExact(capacity, ChunkSectionLayer.entries.size))
        } else if (size < count) {
            sections.fill(null, size, count)
            meshes.fill(null, size, count)
        }
        count = size
        cacheable = true
        rowCount = 0
    }

    private fun collectSections(dispatcher: TerrainGeometryAllocations.Dispatcher, visible: ObjectArrayList<RenderSection>,
        now: Long, fadeDuration: Long) {
        for (index in 0 until count) {
            firstRow[index] = rowCount
            val section = visible[index]
            val mesh = section.getSectionMesh()
            if (sections[index] !== section) sections[index] = section
            if (meshes[index] !== mesh) meshes[index] = mesh
            if (mesh === CompiledSectionMesh.EMPTY || mesh === CompiledSectionMesh.UNCOMPILED) continue
            val stable = mesh.javaClass === CompiledSectionMesh::class.java
            // Other SectionMesh implementations may change their draw map without replacing the mesh.
            val hasDraws = !stable || mesh.hasRenderableLayers()
            renderable[index] = hasDraws
            if (!hasDraws) continue
            val node = section.getSectionNode()
            val fade = section.getVisibility(now, fadeDuration)
            nodes[index] = node
            fades[index] = fade
            val slot = section.index
            val previous = if (stable) candidates.getOrNull(slot) else null
            if (previous?.lastCollection == collection) cacheable = false
            val entry = if (previous != null && previous.section === section && previous.mesh === mesh &&
                previous.node == node) previous else newCandidates(dispatcher, section, mesh, node)
            val mask = entry.collect(dispatcher, selection, fade)
            if (entry.drawMask != mask) {
                indexed.add(section)
                if (mask != 0) captured[mesh] = mask
            }
        }
        firstRow[count] = rowCount
    }

    private fun newCandidates(dispatcher: TerrainGeometryAllocations.Dispatcher, section: RenderSection,
        mesh: SectionMesh, node: Long): SectionCandidates {
        val next = SectionCandidates(dispatcher, section, mesh, node)
        val slot = section.index
        if (mesh.javaClass !== CompiledSectionMesh::class.java || slot !in candidates.indices) {
            cacheable = false
            return next
        }
        if (candidates[slot] == null) activeSlots[cachedCount++] = slot
        candidates[slot] = next
        return next
    }

    private inner class SectionCandidates(dispatcher: TerrainGeometryAllocations.Dispatcher, val section: RenderSection,
        val mesh: SectionMesh, val node: Long) {
        private val resident = arrayOfNulls<TerrainGeometryAllocations.Allocation>(ChunkSectionLayer.entries.size)
        private val candidateMask: Int
        private val customIndexMask: Int
        val drawMask: Int
        var lastCollection = collection
            private set
        private var lastRevision = revision

        init {
            var all = 0
            var eligible = 0
            var custom = 0
            for (layer in ChunkSectionLayer.entries) {
                val draw = mesh.getSectionDraw(layer) ?: continue
                val bit = 1 shl layer.ordinal
                all = all or bit
                if (layer.translucent() && ordered) continue
                resident[layer.ordinal] = dispatcher.residentAllocation(mesh, layer, draw, node)
                eligible = eligible or bit
                if (draw.hasCustomIndexBuffer()) custom = custom or bit
            }
            drawMask = all
            candidateMask = eligible
            customIndexMask = custom
        }

        fun collect(dispatcher: TerrainGeometryAllocations.Dispatcher, selection: D3D12MeshDrawCapture.ResidentExtraction,
            fade: Float): Int {
            var remaining = candidateMask
            var selected = 0
            while (remaining != 0) {
                val ordinal = remaining.countTrailingZeroBits()
                val bit = 1 shl ordinal
                remaining = remaining xor bit
                var allocation = resident[ordinal]
                if (allocation == null && lastRevision == revision) continue
                val customIndex = customIndexMask and bit != 0
                if (allocation?.residentDraw == null || exposureChangedAt[ordinal] > lastCollection) {
                    val layer = ChunkSectionLayer.entries[ordinal]
                    val draw = mesh.getSectionDraw(layer)
                    allocation = draw?.let { dispatcher.residentAllocation(mesh, layer, it, node) }
                    resident[ordinal] = allocation
                    if (allocation == null) continue
                } else if (customIndex && indexChangedAt[ordinal] > lastCollection &&
                    dispatcher.indexBuffer(ChunkSectionLayer.entries[ordinal]).getAllocation(mesh) == null) {
                    resident[ordinal] = null
                    continue
                }
                val row = selection.select(allocation, fade, allocation.heap.residentPage)
                if (row < 0L) continue
                if (customIndex) selectedCustomIndices = selectedCustomIndices or bit
                selectedRows[rowCount++] = row
                selected = selected or bit
            }
            lastCollection = collection
            lastRevision = revision
            return selected
        }
    }

    private fun hasUnchangedBindings(dispatcher: TerrainGeometryAllocations.Dispatcher): Boolean {
        // A previously missing range can become eligible without touching any selected page.
        if (indexed.isNotEmpty() || !selection.hasCurrentLayouts()) return false
        for (layer in ChunkSectionLayer.entries) {
            val ordinal = layer.ordinal
            if (exposureRevisions[ordinal] != dispatcher.indexedExposureRevision(layer)) return false
            if (selectedCustomIndices and (1 shl ordinal) != 0 &&
                indexRevisions[ordinal] != dispatcher.indexRevision(layer)) return false
        }
        return true
    }

    private fun reuseSelection(visible: ObjectArrayList<RenderSection>, now: Long, fadeDuration: Long): Boolean {
        var changed = false
        var fadingCount = 0
        for (index in 0 until count) {
            val section = visible[index]
            val mesh = meshes[index] ?: return false
            if (section !== sections[index] || mesh !== section.getSectionMesh()) return false
            if (mesh === CompiledSectionMesh.EMPTY || mesh === CompiledSectionMesh.UNCOMPILED) continue
            if (mesh.hasRenderableLayers() != renderable[index]) return false
            if (!renderable[index]) continue
            if (section.getSectionNode() != nodes[index]) return false
            val value = section.getVisibility(now, fadeDuration)
            if (value != 1f) fading[fadingCount++] = index
            if (value.toRawBits() != fades[index].toRawBits()) {
                fades[index] = value
                changed = true
            }
        }
        if (!changed) return selection.reuse()
        val next = selection.copyMembership() ?: return false
        for (i in 0 until fadingCount) {
            val index = fading[i]
            val value = fades[index]
            for (row in firstRow[index] until firstRow[index + 1]) next.writeFade(selectedRows[row], value)
        }
        next.batches()
        selection = next
        return true
    }
}
