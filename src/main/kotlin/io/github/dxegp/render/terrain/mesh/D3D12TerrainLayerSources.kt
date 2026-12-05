package io.github.dxegp.render.terrain.mesh

import it.unimi.dsi.fastutil.ints.IntArrayList
import com.mojang.blaze3d.vertex.BufferBuilder
import io.github.dxegp.mixin.terrain.BufferBuilderVertexCountAccessor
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

class D3D12TerrainLayerSources internal constructor(private val runs: IntArray,
    private val modelQuads: IntArray, private val materials: List<ModelMaterial>) {
    data class ModelMaterial(val atlas: Identifier, val sprite: Identifier, val tintIndex: Int, val emission: Int,
        val ambientOcclusion: Boolean, val shadeDirectionOverride: Direction?)
    data class ModelSurface(val material: ModelMaterial, val declaredFace: Direction)

    fun modelSurface(quad: Int): ModelSurface? {
        require(quad in 0 until vertexCount / 4)
        val entry = modelQuads.getOrNull(quad) ?: return null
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

    internal class Capture {
        private val layerRuns = Array(ChunkSectionLayer.entries.size) { IntArrayList() }
        private val modelQuads = Array(ChunkSectionLayer.entries.size) { IntArrayList() }
        private val materials = linkedMapOf<ModelMaterial, Int>()
        private var lastMaterial: BakedQuad.MaterialInfo? = null
        private var lastMaterialId = 0

        fun recordModelQuad(layer: ChunkSectionLayer, first: Int, end: Int, quad: BakedQuad) {
            if (first % 4 != 0 || end - first != 4) return
            val material = quad.materialInfo()
            if (material !== lastMaterial) {
                val sprite = material.sprite()
                val key = ModelMaterial(sprite.atlasLocation(), sprite.contents().name(), material.tintIndex(),
                    material.lightEmission(), material.ambientOcclusion(), material.shadeDirectionOverride())
                lastMaterialId = materials.getOrPut(key) { materials.size + 1 }
                lastMaterial = material
            }
            val entries = modelQuads[layer.ordinal]
            val index = first / 4
            if (entries.size < index) entries.size(index)
            check(entries.size == index)
            entries.add((lastMaterialId shl 3) or quad.direction().ordinal)
        }

        private var activeSource = D3D12TerrainSource.BLOCK_MODEL

        inline fun <T> selectSource(source: D3D12TerrainSource, layers: Map<ChunkSectionLayer, T>, count: (T) -> Int) {
            if (source == activeSource) return
            // A mod can keep a builder and write to several layers without asking for them again.
            for ([layer, builder] in layers) {
                append(layer, activeSource, count(builder))
            }
            activeSource = source
        }

        fun freeze(vertexCount: (ChunkSectionLayer) -> Int): Map<ChunkSectionLayer, D3D12TerrainLayerSources> = buildMap {
            val palette = materials.keys.toList()
            for (layer in ChunkSectionLayer.entries) {
                append(layer, activeSource, vertexCount(layer))
                val runs = layerRuns[layer.ordinal]
                if (!runs.isEmpty()) put(layer, D3D12TerrainLayerSources(runs.toIntArray(), modelQuads[layer.ordinal].toIntArray(), palette))
            }
        }

        private fun append(layer: ChunkSectionLayer, source: D3D12TerrainSource, count: Int) {
            val runs = layerRuns[layer.ordinal]
            val last = runs.size - 1
            val previous = if (last < 0) 0 else runs.getInt(last)
            val end = previous ushr SOURCE_BITS
            check(count >= end) { "${layer.name} geometry vertex count decreased ($end to $count)" }
            if (count == end) return
            val run = (count shl SOURCE_BITS) or source.ordinal
            if (last >= 0 && previous and SOURCE_MASK == source.ordinal) runs.set(last, run) else runs.add(run)
        }
    }

    private companion object {
        const val SOURCE_BITS = 2
        const val SOURCE_MASK = (1 shl SOURCE_BITS) - 1
    }
}

private fun Map<ChunkSectionLayer, BufferBuilder>.vertexCount(layer: ChunkSectionLayer): Int =
    (this[layer] as BufferBuilderVertexCountAccessor?)?.illusionVertexCount() ?: 0

internal fun D3D12TerrainLayerSources.Capture.selectSource(source: D3D12TerrainSource, layers: Map<ChunkSectionLayer, BufferBuilder>) =
    selectSource(source, layers) { (it as BufferBuilderVertexCountAccessor).illusionVertexCount() }
