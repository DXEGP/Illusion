package io.github.dxegp.render.terrain.mesh

import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart

/** Only the renderer’s private part loops borrow this cursor. Models still populate the original list. */
internal class D3D12ModelParts(val source: List<BlockStateModelPart>) :
    List<BlockStateModelPart> by source, Iterator<BlockStateModelPart> {
    interface Owner {
        val terrainModelParts: D3D12ModelParts?
    }

    private var cursor = -1

    override fun iterator(): Iterator<BlockStateModelPart> {
        if (cursor >= 0) return source.iterator()
        cursor = 0
        return this
    }

    override fun hasNext(): Boolean {
        if (cursor in 0 until source.size) return true
        cursor = -1
        return false
    }

    override fun next(): BlockStateModelPart {
        if (!hasNext()) throw NoSuchElementException()
        return source[cursor++]
    }
}
