package io.github.dxegp.render.terrain.mesh

import com.mojang.renderpearl.api.pipeline.CompareOp
import com.mojang.renderpearl.api.pipeline.RenderPipeline
import com.mojang.blaze3d.systems.RenderSystem
import io.github.dxegp.config.D3D12Settings
import io.github.dxegp.d3d12.backend.D3D12TerrainVisibilityUniform
import io.github.dxegp.d3d12.command.D3D12PreparedRasterDispatch
import io.github.dxegp.d3d12.command.D3D12TerrainBatch
import io.github.dxegp.d3d12.command.D3D12TerrainLayer
import io.github.dxegp.d3d12.device.D3D12AdapterInfo
import io.github.dxegp.d3d12.ffi.MCDR_ABI
import io.github.dxegp.d3d12.resource.D3D12GpuBuffer
import io.github.dxegp.d3d12.resource.D3D12TransientMemory
import io.github.dxegp.d3d12.shader.D3D12CompiledShader
import io.github.dxegp.d3d12.shader.NagaVertexAdapter
import io.github.dxegp.d3d12.shader.D3D12ShaderSourceFiles
import java.nio.ByteOrder

object D3D12TerrainWorkGraph {
    internal class Source(val hlsl: String, val uniforms: List<D3D12TerrainVisibilityUniform>?)

    private val cameraMembers = listOf("CameraBlockPos", "CameraOffset", "ModelViewMat", "ProjMat")
    private val cbuffer = Regex("""cbuffer\s+\w+\s*:\s*register\(b(\d+)(?:\s*,\s*space0)?\s*\)\s*\{\s*(\w+)\s+(\w+)\s*;\s*}""")

    private class BindingScratch {
        var handles = LongArray(0)
            private set
        var offsets = LongArray(0)
            private set
        var lengths = LongArray(0)
            private set
        var sectionCounts = IntArray(0)
            private set
        var meshletCapacities = IntArray(0)
            private set
        var outputs = LongArray(0)
            private set

        fun ensure(count: Int, pages: Int): BindingScratch {
            if (handles.size < count) {
                handles = LongArray(count)
                offsets = LongArray(count)
                lengths = LongArray(count)
            }
            if (sectionCounts.size < pages) {
                sectionCounts = IntArray(pages)
                meshletCapacities = IntArray(pages)
                outputs = LongArray(pages)
            }
            return this
        }
    }

    private val bindingScratch = ThreadLocal.withInitial { BindingScratch() }
    fun requireSupport() {
        if (!D3D12Settings.meshTerrain) return
        val adapter = D3D12AdapterInfo.current
        val missing = buildList {
            if (!D3D12MeshShader.isSupported()) add("mesh shader support")
            if ((adapter?.workGraphsTier ?: 0) < 10) add("Work Graph Tier 1.0")
            if ((adapter?.shaderModelValue ?: 0) < 0x69) add("Shader Model 6.9")
        }
        check(missing.isEmpty()) { "Terrain requirements unavailable: ${missing.joinToString()}" }
    }

    fun requiresOrderedDraw(pipeline: RenderPipeline): Boolean {
        val location = pipeline.location.toString()
        return !location.contains("oit_") && (location.contains("translucent") ||
            pipeline.colorTargetStates.any { it?.blendFunction()?.isPresent == true })
    }

    internal class Prepared(private var batch: Long, val quadsPerMeshlet: Int,
        private val vertex: D3D12GpuBuffer? = null, private val vertexBytes: Long = 0L,
    ) : D3D12PreparedRasterDispatch {
        override fun draw(context: Long): Boolean = if (vertex == null) MCDR_ABI.D3D12DrawTerrainLayer(context, batch)
            else MCDR_ABI.D3D12DrawTerrainWorkGraphV2(context, batch, vertex.handle(), 0L, vertexBytes)

        override fun close() {
            if (batch != 0L) MCDR_ABI.D3D12DestroyTerrainBatch(batch)
            batch = 0L
        }
    }

    internal fun source(shader: D3D12CompiledShader, backfaceCull: Boolean): Source? {
        (val source, val uniforms1 = uniforms) = NagaVertexAdapter.adapt(shader) ?: return null
        val uniforms = cameraMembers.map { uniforms1[it] ?: return null }
        val camera = D3D12ShaderSourceFiles.template(
            "terrain/terrain_graph_camera.hlsli",
            "CAMERA_BLOCK" to uniforms[0],
            "CAMERA_OFFSET" to uniforms[1],
            "MODEL_VIEW" to uniforms[2],
            "PROJECTION" to uniforms[3],
            "BACKFACE_CULL" to if (backfaceCull) 1 else 0,
        )
        val hlsl = "$source\n$camera\n${resource("terrain_workgraph.hlsl")}"
        val buffers = cbuffer.findAll(shader.vertexHlsl).associateBy { it.groupValues[3] }
        val visibility = ArrayList<D3D12TerrainVisibilityUniform>(uniforms.size)
        for (uniform in uniforms) {
            val instance = uniform.substringBefore('.')
            val block = buffers[instance] ?: return Source(hlsl, null)
            val binding = shader.entries.getOrNull(block.groupValues[1].toInt()) ?: return Source(hlsl, null)
            val type = Regex.escape(block.groupValues[2])
            val layout = Regex("""struct\s+$type\s*\{([^}]+)}\s*;""").find(shader.vertexHlsl)
                ?.groupValues?.get(1)?.replace(Regex("""\s+"""), " ")?.trim() ?: return Source(hlsl, null)
            visibility += D3D12TerrainVisibilityUniform(binding.name, layout, uniform.substringAfter('.'))
        }
        return Source(hlsl, visibility)
    }

    fun resource(name: String): String = D3D12ShaderSourceFiles.read("terrain/$name")

    internal fun prepareBatches(layer: D3D12TerrainLayer, batches: List<D3D12TerrainBatch>, ctx: Long,
        staging: D3D12TransientMemory, residency: D3D12MeshletResidency, vrsBand: FloatArray): List<Prepared> {
        RenderSystem.assertOnRenderThread()
        if (batches.isEmpty()) return emptyList()
        val compiled = layer.pipeline
        val graph = checkNotNull(compiled.terrainGraph)
        check(!requiresOrderedDraw(compiled.info()))
        check(batches.size <= graph.pageLimit)
        val location = compiled.info().location.toString()
        val geometryLayer = when {
            location.contains("solid_terrain") -> "SOLID"
            location.contains("cutout_terrain") -> "CUTOUT"
            location.contains("translucent") || location.contains("oit_") -> "TRANSLUCENT"
            else -> error("No terrain layer for $location")
        }
        val cull = D3D12Settings.meshTerrainCull
        val uniformBindings = compiled.uniformBindings
        val uniformCount = uniformBindings.size
        val bindingCount = uniformCount + when (graph.candidateLayout) {
            MCDR_ABI.TerrainCandidateLayout.ResidentRegions -> 4
            else -> 3
        }
        val indirect = graph.bindings == MCDR_ABI.TerrainGraphBindings.IndirectLayer
        val vertexStart = batches.size * bindingCount
        val bindings = bindingScratch.get().ensure(vertexStart + if (indirect) batches.size else 0, batches.size)
        var maximumQuads = 0
        for ([pageIndex, page] in batches.withIndex()) {
            val batch = page as D3D12MeshDrawCapture.TerrainBatch
            val vertex = batch.vertexBuffer as D3D12GpuBuffer
            check(batch.requiredVertexBytes in 1L..vertex.size()) { "Invalid terrain vertex page range" }
            val tables = checkNotNull(batch.prepareTables(geometryLayer, vertex, 0L, ctx, staging, residency,
                graph.candidateLayout)) {
                "Missing terrain page tables"
            }
            val globals = staging.writeIntoStagingBlock(48L, 256L) { destination ->
                destination.order(ByteOrder.LITTLE_ENDIAN)
                destination.putInt(tables.meshletCount).putInt(if (cull) 1 else 0)
                    .putInt(tables.sectionCount).putInt(0)
                for (component in 0..3) destination.putFloat(vrsBand[component])
                destination.putLong(0).putLong(0)
                48L
            }.getOrThrow().first
            for (bindingIndex in 0 until bindingCount) {
                val slice = when (bindingIndex) {
                    uniformCount -> globals
                    uniformCount + 1 -> tables.sections
                    uniformCount + 2 -> tables.meshlets
                    uniformCount + 3 -> checkNotNull(tables.membership)
                    else -> {
                        val name = uniformBindings[bindingIndex].name
                        checkNotNull(layer.uniforms[name]) { "Missing terrain uniform $name" }
                    }
                }
                val buffer = slice.buffer() as D3D12GpuBuffer
                check(!buffer.isClosed) { "Terrain Work Graph input buffer is closed" }
                val index = pageIndex * bindingCount + bindingIndex
                bindings.handles[index] = buffer.handle()
                bindings.offsets[index] = slice.offset()
                bindings.lengths[index] = slice.length()
            }
            if (indirect) {
                bindings.handles[vertexStart + pageIndex] = vertex.handle()
                bindings.offsets[vertexStart + pageIndex] = 0L
                bindings.lengths[vertexStart + pageIndex] = batch.requiredVertexBytes
                maximumQuads = maxOf(maximumQuads, batch.quadsPerMeshlet)
            }
            bindings.sectionCounts[pageIndex] = tables.sectionCount
            bindings.meshletCapacities[pageIndex] = tables.meshletCount
        }
        val occlusionScope = if (cull && geometryLayer != "SOLID" &&
            compiled.info().depthStencilState?.depthTest() == CompareOp.GREATER_THAN_OR_EQUAL) layer.scope else 0L
        check(MCDR_ABI.D3D12PrepareTerrainWorkGraphBatches(graph.bindings, ctx, graph.handle,
            bindings.handles, bindings.offsets, bindings.lengths, bindingCount,
            bindings.sectionCounts, bindings.meshletCapacities, occlusionScope, batches.size, bindings.outputs)) {
            "Terrain Work Graph preparation failed: ${MCDR_ABI.D3D12LastError()}"
        }
        if (indirect) return listOf(Prepared(bindings.outputs[0], maximumQuads))
        return batches.mapIndexed { index, page ->
            val batch = page as D3D12MeshDrawCapture.TerrainBatch
            Prepared(bindings.outputs[index], batch.quadsPerMeshlet, batch.vertexBuffer as D3D12GpuBuffer,
                batch.requiredVertexBytes)
        }
    }
}
