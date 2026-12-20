package io.github.dxegp.render.terrain.mesh

import com.mojang.renderpearl.api.pipeline.CompareOp
import com.mojang.renderpearl.api.pipeline.RenderPipeline
import com.mojang.blaze3d.systems.RenderSystem
import io.github.dxegp.config.D3D12Settings
import io.github.dxegp.d3d12.backend.D3D12TerrainVisibilityUniform
import io.github.dxegp.d3d12.command.D3D12PreparedRasterDispatch
import io.github.dxegp.d3d12.command.D3D12RenderPassCommands
import io.github.dxegp.d3d12.command.D3D12TerrainBatch
import io.github.dxegp.d3d12.command.D3D12TerrainLayer
import io.github.dxegp.d3d12.device.D3D12AdapterInfo
import io.github.dxegp.d3d12.ffi.MCDR_ABI
import io.github.dxegp.d3d12.resource.D3D12GpuBuffer
import io.github.dxegp.d3d12.resource.D3D12TransientMemory
import io.github.dxegp.d3d12.resource.D3D12UploadRecording
import io.github.dxegp.d3d12.shader.D3D12CompiledShader
import io.github.dxegp.d3d12.shader.NagaVertexAdapter
import io.github.dxegp.d3d12.shader.D3D12ShaderSourceFiles
import net.minecraft.client.renderer.oit.OitStage

object D3D12TerrainWorkGraph {
    private const val OIT_DEFINE = "OIT"

    internal class Source(val hlsl: String, val uniforms: List<D3D12TerrainVisibilityUniform>?)

    private val cameraMembers = listOf("CameraBlockPos", "CameraOffset", "ModelViewMat", "ProjMat")
    private val cbuffer = Regex("""cbuffer\s+\w+\s*:\s*register\(b(\d+)(?:\s*,\s*space0)?\s*\)\s*\{\s*(\w+)\s+(\w+)\s*;\s*}""")

    private class SolidVisibility {
        private var layout: List<D3D12TerrainVisibilityUniform>? = null
        private var supported = false
        private var selectedId = 0L
        private var culling = false
        private val camera = ByteArray(28 + 64 + 64)
        private val previous = ByteArray(camera.size)
        var producerScope = 0L
        var sectionCount = 0
        var meshletCount = 0

        private fun supports(inputs: List<D3D12TerrainVisibilityUniform>): Boolean {
            if (inputs.size != cameraMembers.size || inputs.indices.any { inputs[it].member != cameraMembers[it] }) return false
            if (inputs[0].binding != inputs[1].binding || inputs[0].layout != inputs[1].layout) return false
            val fields = inputs[0].layout.split(';', limit = 4).map { it.trim().split(' ') }
            if (fields.size != 4 || fields[0] != listOf("int3", cameraMembers[0]) ||
                fields[1].size != 2 || fields[1][0] != "float" || fields[2] != listOf("float3", cameraMembers[1])) return false
            return (2..3).all { index ->
                inputs[index].layout.substringBefore(';').split(' ') == listOf("row_major", "float4x4", cameraMembers[index])
            }
        }

        fun capture(layer: D3D12TerrainLayer, recording: D3D12UploadRecording, selectionId: Long,
            cull: Boolean): Boolean {
            val inputs = layer.pipeline.terrainGraph?.visibility?.uniforms ?: return false
            if (layout !== inputs) {
                layout = inputs
                supported = supports(inputs)
                producerScope = 0L
            }
            if (!supported) return false
            fun copy(index: Int, offset: Int, length: Int): Boolean {
                val slice = layer.uniforms[inputs[index].binding] ?: return false
                val buffer = slice.buffer() as? D3D12GpuBuffer ?: return false
                return buffer.copyUniformPrefix(slice, recording, camera, offset, length)
            }
            if (!copy(0, 0, 28) || !copy(2, 28, 64) || !copy(3, 92, 64)) {
                producerScope = 0L
                return false
            }
            if (selectedId != selectionId || culling != cull || !camera.contentEquals(previous)) {
                producerScope = 0L
                selectedId = selectionId
                culling = cull
                camera.copyInto(previous)
            }
            return true
        }
    }

    private class BindingScratch {
        val solid = SolidVisibility()
        private var storage = MCDR_ABI.TerrainLayerBindings(8, 8)

        fun begin(pages: Int, bindingCount: Int): MCDR_ABI.TerrainLayerBindings {
            require(pages in 1..65535 && bindingCount in 3..32)
            if (pages > storage.pageCapacity || bindingCount > storage.bindingCapacity) {
                val capacity = if (pages > storage.pageCapacity) maxOf(pages, storage.pageCapacity * 2).coerceAtMost(65535)
                    else storage.pageCapacity
                storage = MCDR_ABI.TerrainLayerBindings(capacity, maxOf(bindingCount, storage.bindingCapacity))
            }
            storage.clear()
            return storage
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

    internal fun transparencyStage(pipeline: RenderPipeline): OitStage? {
        val flags = pipeline.shaderDefines.flags()
        if (OIT_DEFINE !in flags) return null
        return when {
            "OIT_DEPTH_BOUNDS" in flags -> OitStage.DEPTH_BOUNDS
            "OIT_TRANSMITTANCE" in flags -> OitStage.TRANSMITTANCE
            "OIT_ACCUMULATE" in flags -> OitStage.ACCUMULATE
            else -> null
        }
    }

    internal fun isOrderIndependentTransparency(pipeline: RenderPipeline): Boolean =
        OIT_DEFINE in pipeline.shaderDefines.flags()

    fun requiresOrderedDraw(pipeline: RenderPipeline): Boolean {
        val location = pipeline.location.toString()
        return !isOrderIndependentTransparency(pipeline) && (location.contains("translucent") ||
            pipeline.colorTargetStates.any { it?.blendFunction()?.isPresent == true })
    }

    internal class Prepared(private var batch: Long, val quadsPerMeshlet: Int,
        private val vertex: D3D12GpuBuffer? = null, private val vertexBytes: Long = 0L,
    ) : D3D12PreparedRasterDispatch {
        override fun draw(context: Long, commands: D3D12RenderPassCommands) {
            if (vertex == null) return commands.drawTerrainLayer(batch)
            commands.flush()
            check(MCDR_ABI.D3D12DrawTerrainWorkGraphV2(context, batch, vertex.handle(), 0L, vertexBytes)) {
                "Terrain indirect draw failed: ${MCDR_ABI.D3D12LastError()}"
            }
        }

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
            transparencyStage(compiled.info()) != null -> "TRANSLUCENT"
            location.contains("solid_terrain") -> "SOLID"
            location.contains("cutout_terrain") -> "CUTOUT"
            location.contains("translucent") -> "TRANSLUCENT"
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
        val scratch = bindingScratch.get()
        val bindings = scratch.begin(batches.size, bindingCount)
        val recording = staging.beginTerrainInputs()
        check(recording.context == ctx)
        fun globals(meshlets: Int, sections: Int) = staging.writeTerrainInput(recording, 48L) { destination ->
            destination.putInt(meshlets).putInt(if (cull) 1 else 0).putInt(sections).putInt(0)
            for (component in 0..3) destination.putFloat(vrsBand[component])
            destination.putLong(0).putLong(0)
        }
        val visibility = graph.visibility
        val selection = if (indirect && geometryLayer == "SOLID" && visibility?.depthPyramid == false)
            D3D12MeshDrawCapture.solidSelection(batches) else null
        val solid = scratch.solid
        val cacheable = selection != null && solid.capture(layer, recording, selection.id, cull)
        var maximumQuads = 0
        if (indirect) {
            for (index in batches.indices) {
                val batch = batches[index] as D3D12MeshDrawCapture.TerrainBatch
                val vertex = batch.vertexBuffer as D3D12GpuBuffer
                val bytes = batch.requiredVertexBytes
                check(!vertex.isClosed && bytes in 1L..vertex.size()) { "Invalid terrain vertex page range" }
                bindings.vertices.append(vertex.handle(), 0L, bytes)
                maximumQuads = maxOf(maximumQuads, batch.quadsPerMeshlet)
            }
        }
        if (cacheable && solid.producerScope != 0L) {
            val owner = checkNotNull(selection)
            staging.retainOriginalDrawRead(owner, owner.borrowForRecording)
            val current = globals(solid.meshletCount, solid.sectionCount)
            val reused = MCDR_ABI.D3D12TryReuseTerrainLayer(ctx, graph.handle, solid.producerScope,
                (current.buffer() as D3D12GpuBuffer).handle(), current.offset(), current.length(),
                bindings)
            if (reused != 0L) return listOf(Prepared(reused, maximumQuads))
        }
        if (cacheable) solid.producerScope = 0L
        for (pageIndex in batches.indices) {
            val batch = batches[pageIndex] as D3D12MeshDrawCapture.TerrainBatch
            val vertex = batch.vertexBuffer as D3D12GpuBuffer
            if (!indirect) check(batch.requiredVertexBytes in 1L..vertex.size()) { "Invalid terrain vertex page range" }
            val tables = checkNotNull(batch.prepareTables(geometryLayer, vertex, 0L, recording, staging, residency,
                graph.candidateLayout)) {
                "Missing terrain page tables"
            }
            // The indirect shaders read per-page counts from metadata and bind a single layer CBV.
            val shared = if (pageIndex == 0) 0 else if (indirect) uniformCount + 1 else uniformCount
            if (!indirect && shared > 0) bindings.buffers.repeatPrefix(shared)
            for (bindingIndex in shared until bindingCount) {
                val slice = when (bindingIndex) {
                    uniformCount -> globals(tables.meshletCount, tables.sectionCount)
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
                bindings.buffers.append(buffer.handle(), slice.offset(), slice.length())
            }
            bindings.addPage(tables.sectionCount, tables.meshletCount)
            if (cacheable && pageIndex == 0) {
                solid.meshletCount = tables.meshletCount
                solid.sectionCount = tables.sectionCount
            }
        }
        val useDepth = cull && geometryLayer != "SOLID" &&
            compiled.info().depthStencilState?.depthTest() == CompareOp.GREATER_THAN_OR_EQUAL
        val producerScope = if (cacheable || useDepth) layer.scope else 0L
        check(MCDR_ABI.D3D12PrepareTerrainWorkGraphBatches(graph.bindings, ctx, graph.handle, bindings,
            bindingCount, producerScope)) { "Terrain Work Graph preparation failed: ${MCDR_ABI.D3D12LastError()}" }
        if (cacheable) solid.producerScope = producerScope
        if (indirect) return listOf(Prepared(bindings.batch(0), maximumQuads))
        return batches.mapIndexed { index, page ->
            val batch = page as D3D12MeshDrawCapture.TerrainBatch
            Prepared(bindings.batch(index), batch.quadsPerMeshlet, batch.vertexBuffer as D3D12GpuBuffer,
                batch.requiredVertexBytes)
        }
    }
}
