package io.github.dxegp.render.terrain.mesh

import com.mojang.renderpearl.api.GpuFormat
import com.mojang.renderpearl.api.pipeline.BlendFactor
import com.mojang.renderpearl.api.pipeline.BlendOp
import io.github.dxegp.d3d12.backend.D3D12BindGroupEntry
import io.github.dxegp.d3d12.ffi.MCDRMeshPipelineDesc
import io.github.dxegp.d3d12.ffi.MCDRPipelineDesc
import io.github.dxegp.d3d12.ffi.MCDR_ABI
import io.github.dxegp.d3d12.device.D3D12AdapterInfo
import io.github.dxegp.d3d12.backend.D3D12TerrainProgram
import io.github.dxegp.d3d12.backend.D3D12TerrainVisibilityProgram
import io.github.dxegp.d3d12.shader.D3D12PipelineCompilation
import io.github.dxegp.d3d12.shader.D3D12PipelineOrientation
import io.github.dxegp.d3d12.shader.D3D12RasterComposition
import io.github.dxegp.d3d12.shader.D3D12RasterMotionContract
import io.github.dxegp.d3d12.shader.D3D12RasterMotionShader
import io.github.dxegp.d3d12.shader.D3D12RasterMotionSource

internal object TerrainPipelineCompiler {
    fun compile(compilation: D3D12PipelineCompilation) {
        val result = compilation.pipeline
        if (result.terrainProgram != 0L) return
        val info = result.info()
        val compiled = compilation.shaders
        val format = info.vertexFormatBindings.firstOrNull() ?: return
        val uniformRegisters = compiled.entries.mapIndexedNotNull { index, binding ->
            if (binding.type == D3D12BindGroupEntry.Type.UNIFORM_BUFFER) index else null
        }.toIntArray()
        require(compiled.entries.withIndex().none { (index, binding) ->
            if (binding.type == D3D12BindGroupEntry.Type.UNIFORM_BUFFER) index == 8 || index == 9
            else index in 14..17
        }) { "Terrain pipeline bindings overlap reserved b8/b9/t14–t17" }
        val backfaceCull = info.isCull && compilation.orientation == D3D12PipelineOrientation.ORIGINAL &&
            !info.location.toString().contains("animate_sprite")
        val useDepthPyramid = compilation.orientation == D3D12PipelineOrientation.ORIGINAL &&
            !info.location.toString().contains("solid_terrain") &&
            info.depthStencilState?.depthTest() == com.mojang.renderpearl.api.pipeline.CompareOp.GREATER_THAN_OR_EQUAL &&
            !compiled.fragmentHlsl.contains("SV_Depth", ignoreCase = true)
        val source = D3D12TerrainWorkGraph.source(compiled, backfaceCull) ?: return
        fun compile(hlsl: String, entry: String, profile: String): ByteArray =
            checkNotNull(MCDR_ABI.D3D12CompileShaderDxc(hlsl, entry, profile)) {
                "Terrain $profile/$entry compilation failed: ${MCDR_ABI.D3D12LastError()}"
            }
        val commonSlots = uniformRegisters.size + if (useDepthPyramid) 2 else 1
        val bindings = if ((D3D12AdapterInfo.current?.resourceBindingTier ?: 0) >= 3)
            MCDR_ABI.TerrainGraphBindings.PageTable else MCDR_ABI.TerrainGraphBindings.RootBuffers
        val batchSlots = when (bindings) {
            MCDR_ABI.TerrainGraphBindings.PageTable -> 65535
            MCDR_ABI.TerrainGraphBindings.RootBuffers -> minOf(4, (32 - commonSlots) / 3)
        }
        check(batchSlots > 0) { "Terrain root signature has no room for a page" }
        val graphSource = buildString {
            when (bindings) {
                MCDR_ABI.TerrainGraphBindings.PageTable -> appendLine("#define TERRAIN_PAGE_TABLE 1")
                MCDR_ABI.TerrainGraphBindings.RootBuffers -> appendLine("#define TERRAIN_BATCH_SLOTS $batchSlots")
            }
            if (useDepthPyramid) appendLine("#define TERRAIN_HIZ 1")
            append(source.hlsl)
        }
        val nodes = compile(graphSource, "", "lib_6_9")
        val arguments = D3D12TerrainWorkGraph.resource("terrain_arguments.hlsl")
        val initialize = compile(arguments, "InitializeTerrain", "cs_6_9")
        val finalize = compile(arguments, "FinalizeTerrainArguments", "cs_6_9")
        val reduceDepth = if (useDepthPyramid) {
            val entry = when (bindings) {
                MCDR_ABI.TerrainGraphBindings.PageTable -> "ReduceTerrainDepthMips"
                MCDR_ABI.TerrainGraphBindings.RootBuffers -> "ReduceTerrainDepth"
            }
            compile(D3D12TerrainWorkGraph.resource("terrain_depth_pyramid.hlsl"), entry, "cs_6_9")
        } else null
        val pixel = compile(compiled.fragmentHlsl, "main", "ps_6_9")
        val composition = D3D12RasterMotionShader.composition(info)
        val motionPixel = if (compilation.orientation == D3D12PipelineOrientation.ORIGINAL &&
            info.depthStencilState != null && composition == D3D12RasterComposition.REPLACE &&
            !D3D12TerrainWorkGraph.requiresOrderedDraw(info) && !info.location.toString().contains("oit_")) {
            val motionSource = if (result.cameraReprojectable) D3D12RasterMotionSource.CAMERA_REPROJECTION
                else D3D12RasterMotionSource.CONTRIBUTION_ONLY
            val fragment = checkNotNull(D3D12RasterMotionShader.buildTerrainFragment(compiled, 1,
                D3D12RasterMotionContract(motionSource, composition))) {
                "Terrain raw fragment output is unsupported for ${info.location}"
            }
            compile(fragment, "main", "ps_6_9")
        } else null
        val rootBindings = compiled.entries.mapIndexed { index, binding ->
            (when (binding.type) {
                D3D12BindGroupEntry.Type.UNIFORM_BUFFER -> 0
                D3D12BindGroupEntry.Type.SAMPLED_IMAGE -> 1
                D3D12BindGroupEntry.Type.TEXEL_BUFFER -> 2
            }) to index
        }
        val root = MCDR_ABI.D3D12CreateMeshRootSignature(rootBindings, 2, info.pushConstantSize())
        check(root != 0L) { "Terrain root signature failed: ${MCDR_ABI.D3D12LastError()}" }
        val variants = mutableMapOf<Int, Long>()
        val motionVariants = mutableMapOf<Int, Long>()
        fun terrainDescriptor(mesh: ByteArray, fragment: ByteArray): MCDRMeshPipelineDesc {
            val descriptor = MCDRMeshPipelineDesc().shaders(mesh, null, fragment)
            for (binding in rootBindings) descriptor.addBinding(binding.first, binding.second)
            for (state in info.colorTargetStates) {
                val target = MCDRPipelineDesc.ColorTarget()
                if (state == null) target.format(-1)
                else {
                    target.format(state.format().ordinal).writeMask(state.writeMask())
                    state.blendFunction().ifPresent { blend ->
                        target.blend(blend.color().sourceFactor().ordinal, blend.color().destFactor().ordinal,
                            blend.color().op().ordinal, blend.alpha().sourceFactor().ordinal,
                            blend.alpha().destFactor().ordinal, blend.alpha().op().ordinal)
                    }
                }
                descriptor.addColorTarget(target)
            }
            info.depthStencilState?.let { depth ->
                descriptor.depth(GpuFormat.D32_FLOAT.ordinal, depth.writeDepth(), depth.depthTest().ordinal)
            }
            return descriptor.topology(backfaceCull, info.polygonMode.ordinal)
        }
        val motionTarget = MCDRPipelineDesc.ColorTarget()
            .format(GpuFormat.RGBA32_FLOAT.ordinal).writeMask(15)
            .blend(BlendFactor.SRC_ALPHA.ordinal, BlendFactor.ONE_MINUS_SRC_ALPHA.ordinal, BlendOp.ADD.ordinal,
                BlendFactor.SRC_ALPHA.ordinal, BlendFactor.ONE_MINUS_SRC_ALPHA.ordinal, BlendOp.ADD.ordinal)
        var program = 0L
        try {
            for (quads in listOf(16, 32, 64)) {
                val hlsl = checkNotNull(D3D12MeshletShader.build(compiled, format, info.location.toString(),
                    quadsPerMeshlet = quads, visibleWork = true))
                val mesh = compile(hlsl, "ms_main", "ms_6_9")
                val descriptor = terrainDescriptor(mesh, pixel)
                val pipeline = MCDR_ABI.D3D12CreateMeshPipelineWithRootSignature(descriptor, root, info.pushConstantSize())
                check(pipeline != 0L) { "Terrain visible MS PSO failed: ${MCDR_ABI.D3D12LastError()}" }
                variants[quads] = pipeline
                if (motionPixel != null) {
                    val motionDescriptor = terrainDescriptor(mesh, motionPixel).addColorTarget(motionTarget)
                    motionDescriptor.rasterMotion = true
                    val motionPipeline = MCDR_ABI.D3D12CreateMeshPipelineWithRootSignature(motionDescriptor, root,
                        info.pushConstantSize())
                    check(motionPipeline != 0L) { "Terrain raw MS PSO failed: ${MCDR_ABI.D3D12LastError()}" }
                    motionVariants[quads] = motionPipeline
                }
            }
            program = MCDR_ABI.D3D12CreateTerrainWorkGraph(bindings, nodes, initialize, finalize,
                uniformRegisters, 512L * 1024 * 1024, reduceDepth)
            check(program != 0L) { "Terrain Work Graph creation failed: ${MCDR_ABI.D3D12LastError()}" }
            val visibility = source.uniforms?.let { D3D12TerrainVisibilityProgram(it, backfaceCull, useDepthPyramid) }
            result.attachTerrainVariants(D3D12TerrainProgram(program, batchSlots, bindings, visibility),
                variants, motionVariants)
        } catch (failure: Throwable) {
            for (pipeline in variants.values + motionVariants.values)
                MCDR_ABI.D3D12DestroyPipeline(pipeline)
            if (program != 0L) MCDR_ABI.D3D12DestroyTerrainWorkGraph(program)
            throw failure
        } finally {
            MCDR_ABI.D3D12ReleaseRootSignature(root)
        }
    }
}
