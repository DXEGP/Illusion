package io.github.dxegp.render.frame.vanilla

import com.mojang.renderpearl.api.buffers.GpuBuffer
import com.mojang.renderpearl.api.buffers.GpuBufferSlice
import io.github.dxegp.config.D3D12Settings
import io.github.dxegp.d3d12.backend.D3D12CompiledRenderPipeline
import io.github.dxegp.d3d12.command.D3D12MotionBindings
import io.github.dxegp.d3d12.command.D3D12PreparedRasterDispatch
import io.github.dxegp.d3d12.command.D3D12RasterPassPolicy
import io.github.dxegp.d3d12.command.D3D12RasterRoute
import io.github.dxegp.d3d12.command.D3D12TerrainLayer
import io.github.dxegp.d3d12.resource.D3D12TransientMemory
import io.github.dxegp.render.compilation.VanillaPipelineSemantics
import io.github.dxegp.render.temporal.D3D12RasterMotion
import io.github.dxegp.render.temporal.D3D12Temporal
import io.github.dxegp.render.terrain.mesh.D3D12MeshletResidency
import io.github.dxegp.render.terrain.mesh.D3D12MeshDrawCapture
import io.github.dxegp.render.terrain.mesh.D3D12TerrainWorkGraph
import io.github.dxegp.render.terrain.mesh.OitTerrainVisibility
import io.github.dxegp.render.vrs.D3D12VariableShadingRate

internal class VanillaRasterPassPolicy(
    private val context: Long,
    private val transientMemory: D3D12TransientMemory,
    private val residency: D3D12MeshletResidency,
    private val semantics: VanillaPipelineSemantics,
    private val oitTerrain: OitTerrainVisibility,
) : D3D12RasterPassPolicy {

    private var selectedPipeline: D3D12CompiledRenderPipeline? = null
    private var selectedRoute = D3D12RasterRoute.INDIRECT
    private var vertexBuffer: GpuBuffer? = null
    private var vertexOffset = 0L
    private var viewportX = 0
    private var viewportY = 0
    private var viewportWidth = 0
    private var viewportHeight = 0

    override fun selectPipeline(pipeline: D3D12CompiledRenderPipeline): D3D12RasterRoute {
        selectedPipeline = pipeline
        val route = semantics.route(pipeline.info())
        selectedRoute = if (route == D3D12RasterRoute.TERRAIN_WORK_GRAPH && !D3D12Settings.meshTerrain)
            D3D12RasterRoute.INDIRECT
        else route
        return selectedRoute
    }

    override fun captureUniform(name: String, value: GpuBufferSlice) {
        D3D12Temporal.captureUniform(name, value)
    }

    override fun setVertexInput(buffer: GpuBuffer?, byteOffset: Long) {
        vertexBuffer = buffer
        vertexOffset = byteOffset
    }

    override fun retainIndexedGeometryReads(vertexBuffer: GpuBuffer?, indexBuffer: GpuBuffer?) {
        D3D12MeshDrawCapture.retainOriginalDrawReads(transientMemory, vertexBuffer, indexBuffer)
    }

    override fun setViewport(x: Int, y: Int, width: Int, height: Int) {
        viewportX = x
        viewportY = y
        viewportWidth = width
        viewportHeight = height
    }

    override fun prepareMotionBindings(vertexBase: Int, instanceCount: Int): D3D12MotionBindings {
        val selected = checkNotNull(selectedPipeline)
        val stride = selected.info().vertexFormatBindings.firstOrNull()?.vertexSize ?: 0
        val buffer = if (selected.rasterMotionExact && instanceCount == 1) vertexBuffer else null
        return D3D12RasterMotion.bindings(
            transientMemory, buffer, vertexOffset + vertexBase.toLong() * stride, stride,
            vertexBase, instanceCount, viewportX, viewportY, viewportWidth, viewportHeight,
        )
    }

    override fun prepareIndirectMotionBindings(): D3D12MotionBindings =
        D3D12RasterMotion.neutralBindings(transientMemory, viewportX, viewportY, viewportWidth, viewportHeight)

    override fun recordTerrain(layer: D3D12TerrainLayer,
        record: (Long, D3D12PreparedRasterDispatch) -> Unit) {
        D3D12VariableShadingRate.scope(context, layer.pipeline.info().location.toString()) {
            check(D3D12Settings.meshTerrain) { "Selected terrain Work Graph rendering is disabled" }
            val compiled = layer.pipeline
            val batchSlots = checkNotNull(compiled.terrainGraph) { "Missing terrain Work Graph program" }.pageLimit
            val vrsBand = D3D12VariableShadingRate.msBand()
            oitTerrain.record(layer, transientMemory, vrsBand, prepare = {
                if (layer.batches.size <= batchSlots) return@record D3D12TerrainWorkGraph.prepareBatches(
                    layer, layer.batches, context, transientMemory, residency, vrsBand)
                val prepared = ArrayList<D3D12TerrainWorkGraph.Prepared>(layer.batches.size)
                try {
                    for (start in layer.batches.indices step batchSlots) {
                        val pages = layer.batches.subList(start, minOf(start + batchSlots, layer.batches.size))
                        prepared += D3D12TerrainWorkGraph.prepareBatches(layer, pages, context, transientMemory, residency, vrsBand)
                    }
                    prepared
                } catch (failure: Throwable) {
                    prepared.forEach { it.close() }
                    throw failure
                }
            }) { prepared ->
                val motion = layer.rasterMotionTarget != 0L && compiled.hasTerrainRasterMotionVariant
                for (batch in prepared) {
                    val pipeline = if (motion) compiled.terrainRasterMotionPipeline(batch.quadsPerMeshlet)
                        else compiled.terrainPipeline(batch.quadsPerMeshlet)
                    check(pipeline != 0L) { "Missing terrain mesh pipeline" }
                    record(pipeline, batch)
                }
            }
        }
    }

}
