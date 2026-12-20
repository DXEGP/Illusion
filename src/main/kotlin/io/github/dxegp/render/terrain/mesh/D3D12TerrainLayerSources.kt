package io.github.dxegp.render.terrain.mesh

import com.mojang.blaze3d.vertex.BufferBuilder
import io.github.dxegp.mixin.terrain.BufferBuilderVertexCountAccessor
import it.unimi.dsi.fastutil.ints.IntArrayList
import it.unimi.dsi.fastutil.objects.Object2IntLinkedOpenHashMap
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap
import net.minecraft.client.renderer.block.BlockQuadOutput
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import net.minecraft.client.resources.model.geometry.BakedQuad
import net.minecraft.core.Direction
import net.minecraft.resources.Identifier

enum class D3D12TerrainSource { BLOCK_MODEL, FLUID, NEOFORGE_ADDITIONAL }

internal fun D3D12TerrainLayerSources.Capture.captureModelOutput(output: BlockQuadOutput,
    layers: Map<ChunkSectionLayer, BufferBuilder>, forcedLayer: ChunkSectionLayer?): BlockQuadOutput =
    BlockQuadOutput { x, y, z, quad, instance ->
        val layer = forcedLayer ?: quad.materialInfo().layer()
        val first = layers.vertexCount(layer)
        output.put(x, y, z, quad, instance)
        val end = layers.vertexCount(layer)
        recordModelQuad(layer, first, end, quad)
    }

class D3D12TerrainLayerSources private constructor(private val runs: IntArray,
    entries: IntArrayList, private val materials: Array<ModelMaterial>) {
    private val compactQuads: ShortArray?
    private val wideQuads: IntArray?

    init {
        if (materials.size <= (0xffff ushr 3)) {
            val values = entries.elements()
            compactQuads = if (entries.isEmpty()) EMPTY_QUADS else ShortArray(entries.size) { values[it].toShort() }
            wideQuads = null
        } else {
            compactQuads = null
            wideQuads = entries.toIntArray()
        }
    }

    data class ModelMaterial(val atlas: Identifier, val sprite: Identifier, val tintIndex: Int, val emission: Int,
        val ambientOcclusion: Boolean, val shadeDirectionOverride: Direction?)
    data class ModelSurface(val material: ModelMaterial, val declaredFace: Direction)

    fun modelSurface(quad: Int): ModelSurface? {
        require(quad in 0 until vertexCount / 4)
        val entry = when {
            compactQuads != null && quad < compactQuads.size -> compactQuads[quad].toInt() and 0xffff
            wideQuads != null && quad < wideQuads.size -> wideQuads[quad]
            else -> return null
        }
        if (entry == 0) return null
        return ModelSurface(materials[(entry ushr 3) - 1], Direction.entries[entry and 7])
    }

    val vertexCount: Int get() = runs.last() ushr SOURCE_BITS

    fun sourceAt(vertex: Int): D3D12TerrainSource {
        require(vertex in 0 until vertexCount)
        var start = 0
        var end = runs.size
        while (start < end) {
            val middle = (start + end) ushr 1
            if (vertex < runs[middle] ushr SOURCE_BITS) end = middle else start = middle + 1
        }
        return D3D12TerrainSource.entries[runs[start] and SOURCE_MASK]
    }

    data class Range(val source: D3D12TerrainSource, val firstVertex: Int, val endVertex: Int)

    fun ranges(): Sequence<Range> = sequence {
        var first = 0
        for (run in runs) {
            val end = run ushr SOURCE_BITS
            yield(Range(D3D12TerrainSource.entries[run and SOURCE_MASK], first, end))
            first = end
        }
    }

    private class Workspace {
        val layerRuns = Array(ChunkSectionLayer.entries.size) { IntArrayList() }
        val modelQuads = Array(ChunkSectionLayer.entries.size) { IntArrayList() }
        val materials = Object2IntLinkedOpenHashMap<ModelMaterial>()
        val materialIds = Reference2IntOpenHashMap<BakedQuad.MaterialInfo>(16)

        fun recycle() {
            if (materialIds.size > 1024) return
            for (index in layerRuns.indices) {
                if (layerRuns[index].elements().size > MAX_CACHED_INTS ||
                    modelQuads[index].elements().size > MAX_CACHED_INTS) return
                layerRuns[index].clear()
                modelQuads[index].clear()
            }
            materials.clear()
            materialIds.clear()
            cachedWorkspace.set(this)
        }
    }

    internal class Capture {
        var traversedSectionRows = false

        // Nested section compilation needs independent arrays until both results are frozen.
        private var workspace: Workspace? = cachedWorkspace.get()?.also { cachedWorkspace.set(null) } ?: Workspace()

        fun recordModelQuad(layer: ChunkSectionLayer, first: Int, end: Int, quad: BakedQuad) {
            if (first % 4 != 0 || end - first != 4) return
            val active = checkNotNull(workspace)
            val material = quad.materialInfo()
            var id = active.materialIds.getInt(material)
            if (id == 0) {
                val sprite = material.sprite()
                val key = ModelMaterial(sprite.atlasLocation(), sprite.contents().name(), material.tintIndex(),
                    material.lightEmission(), material.ambientOcclusion(), material.shadeDirectionOverride())
                val next = active.materials.size + 1
                val existing = active.materials.putIfAbsent(key, next)
                id = if (existing == 0) next else existing
                active.materialIds.put(material, id)
            }
            val entries = active.modelQuads[layer.ordinal]
            val index = first / 4
            if (entries.size < index) entries.size(index)
            check(entries.size == index)
            entries.add((id shl 3) or quad.direction().ordinal)
        }

        private var activeSource = D3D12TerrainSource.BLOCK_MODEL
        private val layerRuns get() = checkNotNull(workspace).layerRuns

        inline fun <T : Any> selectSource(source: D3D12TerrainSource, layers: Map<ChunkSectionLayer, T>, count: (T) -> Int) {
            if (source == activeSource) return
            // A mod can keep a builder and write to several layers without asking for them again.
            val runs = layerRuns
            for (index in runs.indices) {
                val layer = ChunkSectionLayer.entries[index]
                val builder = layers[layer] ?: continue
                append(runs[index], layer, count(builder))
            }
            activeSource = source
        }

        fun freeze(vertexCount: (ChunkSectionLayer) -> Int): Map<ChunkSectionLayer, D3D12TerrainLayerSources> {
            val active = checkNotNull(workspace)
            workspace = null
            val palette = active.materials.keys.toTypedArray()
            val result = buildMap(active.layerRuns.size) {
                for (index in active.layerRuns.indices) {
                    val layer = ChunkSectionLayer.entries[index]
                    val runs = active.layerRuns[index]
                    append(runs, layer, vertexCount(layer))
                    if (runs.isEmpty()) continue
                    put(layer, D3D12TerrainLayerSources(runs.toIntArray(), active.modelQuads[index], palette))
                }
            }
            active.recycle()
            return result
        }

        private fun append(runs: IntArrayList, layer: ChunkSectionLayer, count: Int) {
            val last = runs.size - 1
            val previous = if (last < 0) 0 else runs.getInt(last)
            val end = previous ushr SOURCE_BITS
            check(count >= end) { "${layer.name} geometry vertex count decreased ($end to $count)" }
            if (count == end) return
            val run = (count shl SOURCE_BITS) or activeSource.ordinal
            if (last >= 0 && previous and SOURCE_MASK == activeSource.ordinal) runs.set(last, run) else runs.add(run)
        }
    }

    private companion object {
        val EMPTY_QUADS = ShortArray(0)
        val cachedWorkspace = ThreadLocal<Workspace?>()
        const val MAX_CACHED_INTS = 16 * 1024
        const val SOURCE_BITS = 2
        const val SOURCE_MASK = (1 shl SOURCE_BITS) - 1
    }
}

private fun Map<ChunkSectionLayer, BufferBuilder>.vertexCount(layer: ChunkSectionLayer): Int =
    (this[layer] as BufferBuilderVertexCountAccessor?)?.illusionVertexCount() ?: 0

internal fun D3D12TerrainLayerSources.Capture.selectSource(source: D3D12TerrainSource, layers: Map<ChunkSectionLayer, BufferBuilder>) =
    selectSource(source, layers) { (it as BufferBuilderVertexCountAccessor).illusionVertexCount() }
