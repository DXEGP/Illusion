package io.github.dxegp.render.terrain.mesh

import net.minecraft.client.SectionUpdateTracker
import net.minecraft.core.SectionPos
import net.minecraft.world.level.LevelHeightAccessor

internal class D3D12SectionUpdateTracker(level: LevelHeightAccessor, distance: Int) : SectionUpdateTracker(level, distance) {
    private val previous = arrayOfNulls<SectionDirtyState>(size())
    private var cursor = 0

    override fun repositionCamera(cameraSectionPos: SectionPos) {
        super.repositionCamera(cameraSectionPos)
        cursor = 0
    }

    override fun getDirtyState(sectionNode: Long): SectionDirtyState? {
        if (cursor == previous.size) return super.getDirtyState(sectionNode)
        val index = cursor++
        val state = previous[index]
        // RotatingSectionStorage moves the original state with its slot, including when it crosses the view edge.
        if (state != null && state.getSectionNode() == sectionNode) return state
        return super.getDirtyState(sectionNode).also { previous[index] = it }
    }
}
