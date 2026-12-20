package io.github.dxegp.render.transparency

import com.mojang.renderpearl.api.GpuFormat
import com.mojang.renderpearl.api.pipeline.BlendFunction
import com.mojang.renderpearl.api.pipeline.ColorTargetState
import com.mojang.renderpearl.api.pipeline.CompareOp
import com.mojang.renderpearl.api.pipeline.PolygonMode
import com.mojang.renderpearl.api.pipeline.RenderPipeline
import net.minecraft.client.renderer.RenderPipelines
import net.minecraft.client.renderer.oit.OitPipelineSet
import net.minecraft.client.renderer.oit.OitStage
import net.minecraft.resources.Identifier
import java.util.WeakHashMap

internal object D3D12OitMaterials {
    private val supportedPipelines = listOf(
        RenderPipelines.TRANSLUCENT_BLOCK,
        RenderPipelines.ENTITY_TRANSLUCENT,
        RenderPipelines.ENTITY_TRANSLUCENT_CULL,
        RenderPipelines.ENTITY_TRANSLUCENT_EMISSIVE,
        RenderPipelines.EYES,
        RenderPipelines.BANNER_PATTERN,
        RenderPipelines.ITEM_TRANSLUCENT,
        RenderPipelines.BEACON_BEAM_TRANSLUCENT,
        RenderPipelines.ENTITY_SHADOW,
        RenderPipelines.TEXT,
        RenderPipelines.TEXT_GRAYSCALE,
        RenderPipelines.LIGHTNING,
        RenderPipelines.DRAGON_RAYS,
        RenderPipelines.ENERGY_SWIRL,
        RenderPipelines.TRANSLUCENT_PARTICLE,
        RenderPipelines.LINES_TRANSLUCENT,
        RenderPipelines.DEBUG_QUADS,
        RenderPipelines.DEBUG_FILLED_BOX,
    )
    private val renderThreadVariants = WeakHashMap<RenderPipeline, OitPipelineSet>()

    fun pipeline(material: String, source: RenderPipeline, stage: OitStage): RenderPipeline =
        renderThreadVariants.getOrPut(source) { adapt(material, source) }.getPipeline(stage)

    private fun adapt(material: String, source: RenderPipeline): OitPipelineSet {
        val color = source.colorTargetStates.singleOrNull()
            ?: throw UnsupportedOperationException("D3D12 OIT unsupported targets for $material (${source.location})")
        val depth = source.depthStencilState
            ?: throw UnsupportedOperationException("D3D12 OIT unsupported depth for $material (${source.location})")
        val blendDefine = when (color.blendFunction().orElse(null)) {
            BlendFunction.TRANSLUCENT -> null
            BlendFunction.TRANSLUCENT_PREMULTIPLIED_ALPHA -> "DXEGP_OIT_PREMULTIPLIED"
            BlendFunction.LIGHTNING -> "DXEGP_OIT_ADDITIVE"
            BlendFunction.ADDITIVE -> "DXEGP_OIT_ADDITIVE_UNSCALED"
            else -> throw UnsupportedOperationException("D3D12 OIT unsupported blend for $material (${source.location})")
        }
        val matchesVanilla = supportedPipelines.any { standard ->
            source.shaders == standard.shaders &&
                source.shaderDefines == standard.shaderDefines &&
                source.vertexFormatBindings == standard.vertexFormatBindings &&
                source.primitiveTopology == standard.primitiveTopology &&
                source.bindGroupLayouts.toSet() == standard.bindGroupLayouts.toSet()
        }
        if (!matchesVanilla || color.format() != GpuFormat.RGBA8_UNORM ||
            color.writeMask() != ColorTargetState.WRITE_ALL || source.pushConstantSize() != 0 ||
            source.polygonMode != PolygonMode.FILL || depth.depthTest() != CompareOp.GREATER_THAN_OR_EQUAL ||
            depth.stencilTest() != null || depth.depthBiasScaleFactor() != 0f || depth.depthBiasConstant() != 0f
        ) {
            throw UnsupportedOperationException("D3D12 OIT unsupported layout for $material (${source.location})")
        }

        val base = source.toBuilder().withUnusedColorTargetState(0)
        blendDefine?.let(base::withShaderDefine)
        val location = Identifier.fromNamespaceAndPath(source.location.namespace, "implicit/${source.location.path}")
        return OitPipelineSet.builder(location, base).build()
    }
}
