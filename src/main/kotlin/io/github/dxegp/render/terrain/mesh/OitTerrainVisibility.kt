package io.github.dxegp.render.terrain.mesh

import com.mojang.renderpearl.api.buffers.GpuBuffer
import com.mojang.renderpearl.api.buffers.GpuBufferSlice
import io.github.dxegp.config.D3D12Settings
import io.github.dxegp.d3d12.backend.D3D12TerrainVisibilityProgram
import io.github.dxegp.d3d12.command.D3D12TerrainLayer
import io.github.dxegp.d3d12.ffi.MCDR_ABI
import io.github.dxegp.d3d12.resource.D3D12GpuBuffer
import io.github.dxegp.d3d12.resource.D3D12TransientMemory
import io.github.dxegp.d3d12.resource.D3D12UploadRead
import io.github.dxegp.d3d12.resource.D3D12UploadRecording

internal class OitTerrainVisibility : AutoCloseable {
    private enum class Stage { DepthBounds, Transmittance, Accumulate }

    private class Uniform(
        val slice: GpuBufferSlice,
        val buffer: D3D12GpuBuffer,
        val writes: Long,
        val upload: D3D12UploadRead.Available?,
    )

    private class Visibility(
        val layer: D3D12TerrainLayer,
        val program: D3D12TerrainVisibilityProgram,
        val recording: D3D12UploadRecording,
        val depth: Long,
        val cull: Boolean,
        val vrsBand: FloatArray,
        val uniforms: Map<String, Uniform>,
        val pages: List<D3D12TerrainWorkGraph.Prepared>,
        var nextStage: Stage,
    )

    private var visibility: Visibility? = null

    fun record(layer: D3D12TerrainLayer, transient: D3D12TransientMemory, vrsBand: FloatArray,
        prepare: () -> List<D3D12TerrainWorkGraph.Prepared>, draw: (List<D3D12TerrainWorkGraph.Prepared>) -> Unit) {
        val stage = when (layer.pipeline.info().location.toString()) {
            "minecraft:pipeline/oit_depth_bounds_terrain_multidraw" -> Stage.DepthBounds
            "minecraft:pipeline/oit_transmittance_terrain_multidraw" -> Stage.Transmittance
            "minecraft:pipeline/oit_accumulate_terrain_multidraw" -> Stage.Accumulate
            else -> null
        }
        val program = layer.pipeline.terrainGraph?.visibility
        if (stage == null || program == null) {
            val pages = prepare()
            try { draw(pages) } finally { pages.forEach { it.close() } }
            return
        }
        val recording = transient.currentUploadRecording
        val cull = D3D12Settings.meshTerrainCull
        val depth = if (cull && program.depthPyramid) MCDR_ABI.D3D12TerrainOcclusionEpoch(recording.context) else -1L
        val previous = visibility
        if (previous != null && previous.nextStage == stage && previous.recording === recording &&
            previous.layer.batches === layer.batches && previous.program == program && previous.depth == depth &&
            depth != 0L && previous.cull == cull && previous.vrsBand.contentEquals(vrsBand) &&
            previous.uniforms.all { [name, input] ->
                val slice = layer.uniforms[name]
                slice != null && slice.buffer() === input.buffer && slice.offset() == input.slice.offset() &&
                    slice.length() == input.slice.length() && !input.buffer.isClosed &&
                    input.buffer.recordedWriteRevision == input.writes && input.upload?.isCurrent(recording.context) != false
            }) {
            try {
                draw(previous.pages)
                previous.nextStage = Stage.Accumulate
            } catch (failure: Throwable) {
                close()
                throw failure
            } finally {
                if (stage == Stage.Accumulate) close()
            }
            return
        }

        close()
        val pages = prepare()
        try {
            draw(pages)
            if (stage == Stage.Accumulate || depth == 0L) return
            val uniforms = LinkedHashMap<String, Uniform>()
            for (input in program.uniforms) {
                if (input.binding in uniforms) continue
                val slice = layer.uniforms[input.binding] ?: return
                val buffer = slice.buffer() as? D3D12GpuBuffer ?: return
                val upload = if (buffer.usage() and GpuBuffer.USAGE_MAP_WRITE != 0) {
                    transient.retainPreparedUploadRead(slice) as? D3D12UploadRead.Available ?: return
                } else null
                uniforms[input.binding] = Uniform(slice, buffer, buffer.recordedWriteRevision, upload)
            }
            val next = if (stage == Stage.DepthBounds) Stage.Transmittance else Stage.Accumulate
            visibility = Visibility(layer, program, recording, depth, cull, vrsBand, uniforms, pages, next)
        } finally {
            if (visibility == null) pages.forEach { it.close() }
        }
    }

    fun retireSubmitted() {
        val previous = visibility ?: return
        if (!previous.recording.isRecording) close()
    }

    override fun close() {
        val previous = visibility ?: return
        visibility = null
        previous.pages.forEach { it.close() }
    }
}
