package io.github.dxegp.render.terrain.mesh

import io.github.dxegp.mixin.terrain.RenderSectionRegionAccessor
import io.github.dxegp.mixin.terrain.SectionCopyAccessor
import io.github.dxegp.mixin.terrain.SectionPaletteAccessor
import io.github.dxegp.mixin.terrain.SingleVariantAccessor
import io.github.dxegp.mixin.terrain.VisGraphAccessor
import io.github.dxegp.mixin.terrain.WeightedVariantsAccessor
import net.minecraft.client.renderer.block.BlockStateModelSet
import net.minecraft.client.renderer.block.dispatch.BlockStateModel
import net.minecraft.client.renderer.block.dispatch.SingleVariant
import net.minecraft.client.renderer.block.dispatch.WeightedVariants
import net.minecraft.client.renderer.chunk.RenderSectionRegion
import net.minecraft.client.renderer.chunk.SectionCopy
import net.minecraft.client.resources.model.SimpleModelWrapper
import net.minecraft.client.resources.model.geometry.QuadCollection
import net.minecraft.core.BlockPos
import net.minecraft.util.SimpleBitStorage
import net.minecraft.world.level.block.RenderShape
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.chunk.LevelChunk
import net.minecraft.world.level.chunk.Palette
import net.minecraft.world.level.chunk.PalettedContainer
import java.lang.invoke.MethodHandles

internal class D3D12SectionCopy(chunk: LevelChunk, index: Int) : SectionCopy(chunk, index) {
    // Neighbouring regions may share this copy. Only its compiling worker may read the borrowed rows.
    @Volatile private var traversal: D3D12SectionTraversal? = null

    fun replaceTraversal(expected: D3D12SectionTraversal?, next: D3D12SectionTraversal?) =
        borrowed.compareAndSet(this, expected, next)

    override fun getBlockState(pos: BlockPos): BlockState {
        val current = traversal
        if (current == null || current.worker !== Thread.currentThread()) return super.getBlockState(pos)
        return current.stateAt(pos)
    }

    private companion object {
        val borrowed = MethodHandles.privateLookupIn(D3D12SectionCopy::class.java, MethodHandles.lookup())
            .findVarHandle(D3D12SectionCopy::class.java, "traversal", D3D12SectionTraversal::class.java)
    }
}

/** SectionCompiler consumes the cursor once, in vanilla X, Y, Z order. */
internal class D3D12SectionTraversal(first: BlockPos, region: RenderSectionRegion, models: BlockStateModelSet,
    private val copy: D3D12SectionCopy, blocks: PalettedContainer<BlockState>, graph: VisGraphAccessor) :
    Iterable<BlockPos>, Iterator<BlockPos> {
    val worker: Thread = Thread.currentThread()
    private val x = first.x
    private val y = first.y
    private val z = first.z
    private val pos = BlockPos.MutableBlockPos()
    private val west = (region as RenderSectionRegionAccessor).D3D12Section((x shr 4) - 1, y shr 4, z shr 4)
    private val east = (region as RenderSectionRegionAccessor).D3D12Section((x shr 4) + 1, y shr 4, z shr 4)
    private val rows = spare.get()?.also { spare.set(null) } ?: Rows()
    private val attached: Boolean
    private var row = -1
    private var pending = 0

    init {
        classify(blocks, models)
        val opaque = graph.D3D12OpaqueBlocks()
        var hiddenCount = 0
        for (index in rows.visible.indices) {
            if (rows.interior[index] == 0) continue
            val py = y + (index and 15)
            val pz = z + (index ushr 4)
            val hidden = enclosed(region, index, py, pz)
            if (hidden == 0) continue
            rows.visible[index] = rows.visible[index] and hidden.inv()
            hiddenCount += hidden.countOneBits()
            // VisGraph indexes X/Z/Y, while the compiler visits X/Y/Z. Retained solids still call setOpaque.
            val base = ((py - y) shl 8) or ((pz - z) shl 4)
            var mask = hidden
            while (mask != 0) {
                val start = mask.countTrailingZeroBits()
                val end = start + (mask ushr start).inv().countTrailingZeroBits()
                opaque.set(base + start, base + end)
                mask = mask and (-1 shl end)
            }
        }
        graph.D3D12SetEmptyCount(graph.D3D12EmptyCount() - hiddenCount)
        attached = copy.replaceTraversal(null, this)
    }

    fun stateAt(point: BlockPos): BlockState {
        val index = (point.x and 15) or ((point.z and 15) shl 4) or ((point.y and 15) shl 8)
        return checkNotNull(rows.states[index])
    }

    private fun classify(state: BlockState, models: BlockStateModelSet): Long = when {
        state.javaClass !== BlockState::class.java -> VISIBLE
        state.isAir -> AIR
        !state.isSolidRender -> VISIBLE
        state.hasBlockEntity() || !state.fluidState.isEmpty || state.renderShape != RenderShape.MODEL -> SOLID
        onlyCulledFaces(models.get(state)) -> INTERIOR
        else -> SOLID
    }

    private fun classify(blocks: PalettedContainer<BlockState>, models: BlockStateModelSet) {
        @Suppress("UNCHECKED_CAST")
        val data = (blocks as SectionPaletteAccessor<BlockState>).D3D12Palette()
        val storage = data.storage()
        check(storage.size == rows.states.size)
        val palette = data.palette()
        if (storage.bits == 0) {
            val state = palette.valueFor(0)
            rows.states.fill(state)
            val kind = classify(state, models)
            rows.visible.fill(if (kind == AIR) 0 else 0xffff)
            rows.solid.fill(if (kind == INTERIOR || kind == SOLID) 0xffff else 0)
            rows.interior.fill(if (kind == INTERIOR) 0xffff else 0)
            return
        }
        val packed = if (storage is SimpleBitStorage && storage.bits == 4) storage.raw else null
        if (packed == null) storage.unpack(rows.ids) else check(packed.size == rows.visible.size)
        rows.cachedIds.fill(-1)
        classifyRows(palette, models, packed)
        rows.palette.fill(null)
    }

    private fun traversalRow(row: Int) = ((row and 15) shl 4) or (row ushr 4)

    private fun classifyRows(palette: Palette<BlockState>, models: BlockStateModelSet, packed: LongArray?) {
        val ids = rows.ids
        val entries = rows.palette
        val keys = rows.cachedIds
        val kinds = rows.kinds
        for (row in rows.visible.indices) {
            val index = traversalRow(row)
            val base = row shl 4
            // Four-bit storage fits exactly one X row per word. Equal rows have the same states and masks.
            val word = packed?.get(row) ?: 0L
            if (packed != null && row > 0 && word == packed[row - 1]) {
                val previous = traversalRow(row - 1)
                rows.states.copyInto(rows.states, base, base - 16, base)
                rows.visible[index] = rows.visible[previous]
                rows.solid[index] = rows.solid[previous]
                rows.interior[index] = rows.interior[previous]
                continue
            }
            var flags = 0L
            for (dx in 0..15) {
                val id = if (packed != null) (word ushr (dx * 4)).toInt() and 15 else ids[base + dx]
                // Global palette IDs may share their low byte. Only reuse an exact match in this copy.
                val slot = id and 255
                if (keys[slot] != id) {
                    val state = palette.valueFor(id)
                    entries[slot] = state
                    kinds[slot] = classify(state, models)
                    keys[slot] = id
                }
                rows.states[base + dx] = entries[slot]
                flags = flags or (kinds[slot] shl dx)
            }
            rows.visible[index] = flags.toInt() and 0xffff
            rows.solid[index] = (flags ushr 16).toInt() and 0xffff
            rows.interior[index] = (flags ushr 32).toInt()
        }
    }

    private fun onlyCulledFaces(model: BlockStateModel): Boolean {
        if (model.javaClass !== WeightedVariants::class.java) return singleVariant(model)
        val entries = (model as WeightedVariantsAccessor).D3D12Variants().unwrap()
        for (index in entries.indices) if (!singleVariant(entries[index].value())) return false
        return entries.isNotEmpty()
    }

    private fun singleVariant(model: BlockStateModel): Boolean {
        if (model.javaClass !== SingleVariant::class.java) return false
        val part = (model as SingleVariantAccessor).D3D12ModelPart() as? SimpleModelWrapper ?: return false
        return part.quads().javaClass === QuadCollection::class.java && part.getQuads(null).isEmpty()
    }

    private fun enclosed(region: RenderSectionRegion, index: Int, py: Int, pz: Int): Int {
        val solid = rows.solid
        val center = solid[index]
        var mask = rows.interior[index] and ((center shl 1) or 1) and ((center ushr 1) or 0x8000)
        if (py > y) mask = mask and solid[index - 1]
        if (py < y + 15) mask = mask and solid[index + 1]
        if (pz > z) mask = mask and solid[index - 16]
        if (pz < z + 15) mask = mask and solid[index + 16]
        if (mask == 0) return 0
        if (mask and 1 != 0 && !west.full(x - 1, py, pz)) mask = mask and 1.inv()
        if (mask and 0x8000 != 0 && !east.full(x + 16, py, pz)) mask = mask and 0x7fff
        if (py == y) mask = exterior(region, mask, py - 1, pz)
        if (py == y + 15) mask = exterior(region, mask, py + 1, pz)
        if (pz == z) mask = exterior(region, mask, py, pz - 1)
        if (pz == z + 15) mask = exterior(region, mask, py, pz + 1)
        return mask
    }

    private fun exterior(region: RenderSectionRegion, mask: Int, py: Int, pz: Int): Int {
        if (mask == 0) return 0
        val adjacent = (region as RenderSectionRegionAccessor).D3D12Section(x shr 4, py shr 4, pz shr 4)
        val source = if (adjacent is D3D12SectionCopy) SectionCopyAccessor::class.java.cast(adjacent) else null
        val blocks = source?.D3D12Blocks()
        if (source == null || source.D3D12DebugLevel() || blocks != null && blocks.javaClass !== PalettedContainer::class.java) {
            return solidMask(mask) { adjacent.full(x + it, py, pz) }
        }
        if (blocks == null) return 0
        @Suppress("UNCHECKED_CAST")
        val data = (blocks as SectionPaletteAccessor<BlockState>).D3D12Palette()
        val storage = data.storage()
        val palette = data.palette()
        if (storage.bits == 0) return if (palette.valueFor(0).full()) mask else 0
        val base = ((py and 15) shl 8) or ((pz and 15) shl 4)
        return solidMask(mask) { palette.valueFor(storage.get(base + it)).full() }
    }

    private inline fun solidMask(mask: Int, full: (Int) -> Boolean): Int {
        var solid = 0
        var remaining = mask
        while (remaining != 0) {
            val dx = remaining.countTrailingZeroBits()
            if (full(dx)) solid = solid or (1 shl dx)
            remaining = remaining and (remaining - 1)
        }
        return solid
    }

    private fun SectionCopy.full(px: Int, py: Int, pz: Int) = getBlockState(pos.set(px, py, pz)).full()

    private fun BlockState.full() = javaClass === BlockState::class.java && isSolidRender

    override fun iterator(): Iterator<BlockPos> = this

    override fun hasNext(): Boolean {
        while (pending == 0) {
            if (row == rows.visible.size) return false
            if (++row == rows.visible.size) {
                if (attached) check(copy.replaceTraversal(this, null))
                rows.states.fill(null)
                spare.set(rows)
                return false
            }
            pending = rows.visible[row]
        }
        return true
    }

    override fun next(): BlockPos {
        if (!hasNext()) throw NoSuchElementException()
        val dx = pending.countTrailingZeroBits()
        pending = pending and (pending - 1)
        return pos.set(x + dx, y + (row and 15), z + (row ushr 4))
    }

    private class Rows {
        val states = arrayOfNulls<BlockState>(4096)
        val ids = IntArray(states.size)
        val cachedIds = IntArray(256)
        val palette = arrayOfNulls<BlockState>(256)
        val kinds = LongArray(256)
        val visible = IntArray(256)
        val solid = IntArray(256)
        val interior = IntArray(256)
    }

    private companion object {
        val spare = ThreadLocal<Rows>()
        const val AIR = 0L
        const val VISIBLE = 1L
        const val SOLID = VISIBLE or (1L shl 16)
        const val INTERIOR = SOLID or (1L shl 32)
    }
}
