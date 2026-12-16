package io.github.dxegp.render.terrain.mesh

import com.mojang.renderpearl.api.vertex.VertexFormat
import io.github.dxegp.d3d12.shader.D3D12CompiledShader
import io.github.dxegp.d3d12.shader.D3D12ShaderSourceFiles
import io.github.dxegp.d3d12.shader.NagaVertexAdapter
import io.github.dxegp.render.vrs.D3D12VariableShadingRate

/**
 * 地形 MS/AS 生成器（meshlet 版）：每组 = 1 meshlet（16 quad / 64 顶点 / 32 三角形），索引按 `SV_GroupThreadID`
 * 算术展开、不读索引缓冲；`cull=true` 额外生成 `as_main`（6 向背面 + 视锥）。契约 t14 顶点池（20 B/顶点）/
 * t15 SectionDesc / t16 MeshletDesc / b8；VS 矩阵必须 row_major（`mul(float4, M)`，不要 `mul(M, v)`）。
 */
object D3D12MeshletShader {

    /** 默认每线程最多两个顶点和一个三角形。 */
    const val THREADS = 32

    /** 每组最多图元数（16 quad × 2 三角形）。 */
    const val MAX_PRIMITIVES = 32

    const val DISPATCH_ROW_WIDTH = 256

    fun build(shader: D3D12CompiledShader, format: VertexFormat, pipelineName: String,
              cull: Boolean = false, backfaceCull: Boolean = true, quadsPerMeshlet: Int = 16,
              visibleWork: Boolean = false, layerIndirect: Boolean = false): String? {
        require(!visibleWork || !cull)
        require(!layerIndirect || visibleWork)
        require(quadsPerMeshlet in listOf(16, 32, 64))
        val threads = quadsPerMeshlet * 2
        val maxVertices = quadsPerMeshlet * 4
        val maxPrimitives = quadsPerMeshlet * 2
        val vertex = NagaVertexAdapter.adapt(shader) ?: return null
        if (vertex.inputs.isEmpty()) return null
        val decode = vertex.inputs.joinToString("\n") { input ->
            if (input.name !in compactInputs) error("Compact terrain has no source for ${input.name}")
            if (input.name != "ChunkPosition" && input.name != "ChunkVisibility" &&
                format.elements.none { it.name() == input.name }) {
                error("Terrain $pipelineName has no vertex source for ${input.name}")
            }
            D3D12ShaderSourceFiles.template(
                "terrain/vertex_input.hlsli", "LOCATION" to input.location, "INPUT" to input.name,
            )
        }
        val camera = resolveCameraUniforms(vertex.uniforms)
        val cullUniforms = if (cull) resolveCullUniforms(vertex.uniforms) ?: return null else null
        return vertex.source + "\n" + D3D12ShaderSourceFiles.template(
            "terrain/terrain_mesh.hlsl",
            "AMPLIFICATION" to if (cull) 1 else 0,
            "VISIBLE_WORK" to if (visibleWork) 1 else 0,
            "LAYER_INDIRECT" to if (layerIndirect) 1 else 0,
            "VRS" to if (camera != null && D3D12VariableShadingRate.supportsTerrainRate(pipelineName)) 1 else 0,
            "ROW_WIDTH" to DISPATCH_ROW_WIDTH,
            "LAYER_METADATA" to if (layerIndirect) D3D12TerrainWorkGraph.resource("terrain_layer_metadata.hlsl") else "",
            "DECODE_FIELDS" to decode,
            "BACKFACE_CULL" to backfaceCull,
            "CAMERA_BLOCK" to (camera?.cameraBlockPos ?: ""),
            "CAMERA_OFFSET" to (camera?.cameraOffset ?: ""),
            "MODEL_VIEW" to (cullUniforms?.modelViewMat ?: ""),
            "PROJECTION" to (cullUniforms?.projMat ?: ""),
            "THREADS" to threads,
            "MAX_VERTICES" to maxVertices,
            "MAX_PRIMITIVES" to maxPrimitives,
            "STRIDE" to D3D12CompactTerrainVertex.STRIDE,
            "QUADS" to quadsPerMeshlet,
        )
    }

    private val compactInputs = setOf("Position", "Color", "UV0", "UV2", "ChunkPosition", "ChunkVisibility")

    private data class CullUniforms(val cameraBlockPos: String, val cameraOffset: String,
                                    val modelViewMat: String, val projMat: String)

    private data class CameraUniforms(val cameraBlockPos: String, val cameraOffset: String)

    private fun resolveCameraUniforms(uniforms: Map<String, String>): CameraUniforms? {
        val cameraBlockPos = uniforms["CameraBlockPos"] ?: return null
        val cameraOffset = uniforms["CameraOffset"] ?: return null
        return CameraUniforms(cameraBlockPos, cameraOffset)
    }

    /** 从 VS 源码解析 AS 需要的 uniform；缺任何一个返回 null（判据全 0 的 AS 会把地形成片剔掉）。 */
    private fun resolveCullUniforms(uniforms: Map<String, String>): CullUniforms? {
        val cbp = uniforms["CameraBlockPos"] ?: return null
        val coff = uniforms["CameraOffset"] ?: return null
        val mvm = uniforms["ModelViewMat"] ?: return null
        val proj = uniforms["ProjMat"] ?: return null
        return CullUniforms(cbp, coff, mvm, proj)
    }
}
