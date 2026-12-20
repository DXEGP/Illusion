package io.github.dxegp.render.compilation

import com.mojang.renderpearl.api.GpuFormat
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology
import com.mojang.renderpearl.api.pipeline.BlendFactor
import com.mojang.renderpearl.api.pipeline.BlendOp
import io.github.dxegp.d3d12.backend.D3D12CompiledRenderPipeline
import io.github.dxegp.d3d12.command.D3D12RasterRoute
import io.github.dxegp.d3d12.device.D3D12AdapterInfo
import io.github.dxegp.d3d12.ffi.MCDRPipelineDesc
import io.github.dxegp.d3d12.ffi.MCDR_ABI
import io.github.dxegp.d3d12.shader.D3D12PipelineCompilation
import io.github.dxegp.d3d12.shader.D3D12PipelineOrientation
import io.github.dxegp.d3d12.shader.D3D12PipelineVariants
import io.github.dxegp.d3d12.shader.D3D12RasterMotionShader
import io.github.dxegp.d3d12.shader.D3D12RasterMotionSource
import io.github.dxegp.d3d12.shader.D3D12RasterMotionContract
import net.minecraft.client.renderer.RenderPipelines
import io.github.dxegp.render.terrain.mesh.TerrainPipelineCompiler
import io.github.dxegp.render.terrain.mesh.D3D12TerrainWorkGraph
import org.slf4j.LoggerFactory

internal class VanillaPipelineVariants : D3D12PipelineVariants {
    private val semantics = VanillaPipelineSemantics()
    private val logger = LoggerFactory.getLogger("dxrmc")

    override fun prepare(compilation: D3D12PipelineCompilation): (() -> Unit)? {
        val result = compilation.pipeline
        val pipeline = result.info()
        val name = pipeline.location.toString()
        val topology = pipeline.primitiveTopology
        val lineTopology = topology == PrimitiveTopology.LINES || topology == PrimitiveTopology.DEBUG_LINES
        val descriptor = compilation.baseDescriptor
        val composition = D3D12RasterMotionShader.composition(pipeline)
        val motion = if (compilation.orientation == D3D12PipelineOrientation.ORIGINAL &&
            (descriptor.hasDepth || compilation.celestialMotionExact || pipeline === RenderPipelines.OIT_COMPOSITE) &&
            descriptor.colorTargets.size == 1 && composition != null &&
            (!name.contains("terrain") || D3D12TerrainWorkGraph.requiresOrderedDraw(pipeline)) &&
            (topology == PrimitiveTopology.TRIANGLES || topology == PrimitiveTopology.QUADS ||
                topology == PrimitiveTopology.TRIANGLE_FAN || lineTopology)) {
            val source = when {
                lineTopology -> D3D12RasterMotionSource.CONTRIBUTION_ONLY
                pipeline === RenderPipelines.OIT_COMPOSITE -> D3D12RasterMotionSource.OIT_COMPOSITE
                compilation.celestialMotionExact -> D3D12RasterMotionSource.CELESTIAL_TRANSFORM
                result.cameraReprojectable -> D3D12RasterMotionSource.CAMERA_REPROJECTION
                D3D12RasterMotionShader.supportsVertexSource(compilation.vertexSource) ->
                    D3D12RasterMotionSource.VERTEX_HISTORY
                else -> D3D12RasterMotionSource.CONTRIBUTION_ONLY
            }
            D3D12RasterMotionShader.build(compilation.shaders, 1, D3D12RasterMotionContract(source, composition))
        } else null
        val terrain = semantics.route(pipeline) == D3D12RasterRoute.TERRAIN_WORK_GRAPH
        if (motion == null && !lineTopology && !terrain) return null

        return {
            if (motion != null) {
                val motionTarget = MCDRPipelineDesc.ColorTarget().format(GpuFormat.RGBA32_FLOAT.ordinal).writeMask(15)
                    .blend(BlendFactor.SRC_ALPHA.ordinal, BlendFactor.ONE_MINUS_SRC_ALPHA.ordinal, BlendOp.ADD.ordinal,
                        BlendFactor.SRC_ALPHA.ordinal, BlendFactor.ONE_MINUS_SRC_ALPHA.ordinal, BlendOp.ADD.ordinal)
                val motionDescriptor = compilation.createDescriptor()
                    .shaders(motion.vertex, motion.fragment)
                    .addColorTarget(motionTarget)
                    .addBinding(0, motion.parameterBinding)
                    .addBinding(2, motion.historyBinding)
                motionDescriptor.rasterMotion = true
                val motionPipeline = MCDR_ABI.D3D12CreateGraphicsPipeline(motionDescriptor, pipeline.pushConstantSize())
                check(motionPipeline != 0L) { "Raster motion PSO failed for $name: ${MCDR_ABI.D3D12LastError()}" }
                var motionLineQuad = 0L
                try {
                    if (lineTopology) {
                        motionDescriptor.topology(PrimitiveTopology.TRIANGLES.ordinal, false, pipeline.polygonMode.ordinal)
                        motionLineQuad = MCDR_ABI.D3D12CreateGraphicsPipeline(motionDescriptor, pipeline.pushConstantSize())
                        check(motionLineQuad != 0L) { "Line raster motion PSO failed for $name: ${MCDR_ABI.D3D12LastError()}" }
                    }
                    result.attachRasterMotionVariant(motionPipeline,
                        !lineTopology && (compilation.celestialMotionExact ||
                            D3D12RasterMotionShader.supportsVertexSource(compilation.vertexSource)),
                        lineQuadPso = motionLineQuad)
                } catch (failure: Throwable) {
                    MCDR_ABI.D3D12DestroyPipeline(motionPipeline)
                    if (motionLineQuad != 0L) MCDR_ABI.D3D12DestroyPipeline(motionLineQuad)
                    throw failure
                }
            }
            if (lineTopology) {
                val quadDescriptor = compilation.createDescriptor()
                quadDescriptor.topology(PrimitiveTopology.TRIANGLES.ordinal, false, pipeline.polygonMode.ordinal)
                val quadPipeline = MCDR_ABI.D3D12CreateGraphicsPipeline(quadDescriptor, pipeline.pushConstantSize())
                if (quadPipeline != 0L) {
                    result.attachLineQuadVariant(quadPipeline)
                } else {
                    logger.warn("Line quad pipeline failed ({})", name)
                }
            }
            if (terrain) {
                check((D3D12AdapterInfo.current?.workGraphsTier ?: 0) >= 10) {
                    "Terrain requires Work Graph Tier 1.0"
                }
                TerrainPipelineCompiler.compile(compilation)
            }
        }
    }

    override fun validate(pipeline: D3D12CompiledRenderPipeline) {
        check(pipeline.isValid()) { "Pipeline ${pipeline.info().location} is invalid" }
        val info = pipeline.info()
        val name = info.location.toString()
        if (semantics.route(info) == D3D12RasterRoute.TERRAIN_WORK_GRAPH) {
            check(pipeline.terrainProgram != 0L && listOf(16, 32, 64).all { pipeline.terrainPipeline(it) != 0L }) {
                "Terrain pipeline $name is missing Work Graph variants"
            }
        }
        val topology = info.primitiveTopology
        if (topology == PrimitiveTopology.LINES || topology == PrimitiveTopology.DEBUG_LINES) {
            check(pipeline.hasLineQuadVariant()) { "Line pipeline $name is missing its quad variant" }
            if (pipeline.rasterMotionPso != 0L) {
                check(pipeline.rasterMotionLineQuadPso != 0L && !pipeline.rasterMotionExact) {
                    "Line pipeline $name is missing its contribution motion quad variant"
                }
            }
        }
    }

    override fun close() {
        semantics.clear()
    }
}
