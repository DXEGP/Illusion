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

        fun ensure(count: Int, pages: Int): BindingScratch {
            if (handles.size < count) {
                handles = LongArray(count)
                offsets = LongArray(count)
                lengths = LongArray(count)
            }
            if (sectionCounts.size < pages) {
                sectionCounts = IntArray(pages)
                meshletCapacities = IntArray(pages)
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

    internal class Prepared(private var batch: Long, private val vertexBytes: Long,
    ) : D3D12PreparedRasterDispatch {
        override fun draw(context: Long, vertexBuffer: D3D12GpuBuffer, vertexOffset: Long): Boolean {
            check(MCDR_ABI.D3D12DrawTerrainWorkGraphV2(context, batch, vertexBuffer.handle(), vertexOffset, vertexBytes)) {
                "Terrain Work Graph draw failed: ${MCDR_ABI.D3D12LastError()}"
            }
            return true
        }

        override fun close() {
            if (batch != 0L) MCDR_ABI.D3D12DestroyTerrainBatch(batch)
            batch = 0L
        }
    }

    internal fun source(shader: D3D12CompiledShader, backfaceCull: Boolean): Source? {
        (val source, val uniforms1 = uniforms) = NagaVertexAdapter.adapt(shader) ?: return null
        val uniforms = cameraMembers.map { uniforms1[it] ?: return null }
        val hlsl = buildString {
            appendLine(source)
            for ([index, macro] in listOf("TERRAIN_CAMERA_BLOCK", "TERRAIN_CAMERA_OFFSET",
                "TERRAIN_MODEL_VIEW", "TERRAIN_PROJECTION").withIndex()) {
                appendLine("#define $macro ${uniforms[index]}")
            }
            appendLine("#define TERRAIN_BACKFACE_CULL ${if (backfaceCull) 1 else 0}")
            append(resource("terrain_workgraph.hlsl"))
        }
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

    fun resource(name: String): String = checkNotNull(javaClass.getResourceAsStream(
        "/assets/illusion/shaders/terrain/$name")) { "Missing terrain shader $name" }
        .bufferedReader().use { it.readText() }

    internal fun prepareBatches(layer: D3D12TerrainLayer, batches: List<D3D12TerrainBatch>, ctx: Long,
        staging: D3D12TransientMemory, residency: D3D12MeshletResidency, vrsBand: FloatArray): List<Prepared> {
        RenderSystem.assertOnRenderThread()
        val compiled = layer.pipeline
        val graph = checkNotNull(compiled.terrainGraph)
        check(!requiresOrderedDraw(compiled.info()))
        check(batches.size in 1..graph.pageLimit)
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
        val bindingCount = uniformCount + 3
        val bindings = bindingScratch.get().ensure(batches.size * bindingCount, batches.size)
        val vertexBytes = LongArray(batches.size)
        for ([pageIndex, page] in batches.withIndex()) {
            val batch = page as D3D12MeshDrawCapture.Batch
            val vertex = batch.vertexBuffer as D3D12GpuBuffer
            check(batch.requiredVertexBytes in 1L..vertex.size()) { "Invalid terrain vertex page range" }
            val tables = checkNotNull(batch.prepareTables(geometryLayer, vertex, 0L, ctx, staging, residency)) {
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
            vertexBytes[pageIndex] = batch.requiredVertexBytes
            bindings.sectionCounts[pageIndex] = tables.sectionCount
            bindings.meshletCapacities[pageIndex] = tables.meshletCount
        }
        val occlusionScope = if (cull && geometryLayer != "SOLID" &&
            compiled.info().depthStencilState?.depthTest() == CompareOp.GREATER_THAN_OR_EQUAL) layer.scope else 0L
        val handles = LongArray(batches.size)
        check(MCDR_ABI.D3D12PrepareTerrainWorkGraphBatches(graph.bindings, ctx, graph.handle,
            bindings.handles, bindings.offsets, bindings.lengths, bindingCount,
            bindings.sectionCounts, bindings.meshletCapacities, occlusionScope, handles)) {
            "Terrain Work Graph preparation failed: ${MCDR_ABI.D3D12LastError()}"
        }
        return handles.indices.map { index -> Prepared(handles[index], vertexBytes[index]) }
    }
}
