package io.github.dxegp.d3d12.command

import com.mojang.renderpearl.api.buffers.GpuBuffer
import com.mojang.renderpearl.api.buffers.GpuBufferSlice
import com.mojang.renderpearl.api.pipeline.IndexType
import io.github.dxegp.d3d12.backend.D3D12CompiledRenderPipeline
import io.github.dxegp.d3d12.resource.D3D12GpuBuffer
import com.mojang.renderpearl.api.textures.GpuTextureView
import com.mojang.renderpearl.api.textures.GpuSampler

internal enum class D3D12RasterRoute {
    INDIRECT,
    ORDERED_INDIRECT,
    TERRAIN_WORK_GRAPH,
}

internal class D3D12MotionBindings(val parameters: GpuBufferSlice, val history: GpuBufferSlice) {
    companion object {
        const val PARAMETER_NAME = "DXRMRasterMotionParameters"
        const val HISTORY_NAME = "DXRMRasterMotionHistory"
    }
}

internal interface D3D12TerrainPreparedFacts {
    val pipeline: Long
    val vertexBuffer: Long
    val vertexOffset: Long
    val bindingHandles: LongArray
    val bindingOffsets: LongArray
    val bindingLengths: LongArray
    val sectionCount: Int
    val meshletCount: Int
}

internal class D3D12TerrainLayer(
    val pipeline: D3D12CompiledRenderPipeline,
    val batches: List<D3D12TerrainBatch>,
    val scope: Long,
    val rasterMotionTarget: Long,
    val uniforms: Map<String, GpuBufferSlice>,
)

internal interface D3D12TerrainBatch {
    val drawCount: Int
    val vertexBuffer: GpuBuffer
}

internal interface D3D12PreparedRasterDispatch : AutoCloseable {
    fun draw(context: Long, vertexBuffer: D3D12GpuBuffer, vertexOffset: Long): Boolean
}

internal interface D3D12RasterPassPolicy {
    fun selectPipeline(pipeline: D3D12CompiledRenderPipeline): D3D12RasterRoute
    fun captureUniform(name: String, value: GpuBufferSlice)
    fun setVertexInput(buffer: GpuBuffer?, byteOffset: Long)
    fun retainIndexedGeometryReads(vertexBuffer: GpuBuffer?, indexBuffer: GpuBuffer?)
    fun setViewport(x: Int, y: Int, width: Int, height: Int)
    fun prepareMotionBindings(vertexBase: Int, instanceCount: Int): D3D12MotionBindings
    fun prepareIndirectMotionBindings(): D3D12MotionBindings
    fun recordTerrain(layer: D3D12TerrainLayer, record: (D3D12TerrainBatch, Long, D3D12PreparedRasterDispatch) -> Unit)
}
