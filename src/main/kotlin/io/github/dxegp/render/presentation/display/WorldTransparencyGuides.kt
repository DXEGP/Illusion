package io.github.dxegp.render.presentation.display

import io.github.dxegp.d3d12.backend.D3D12CompiledRenderPipeline
import io.github.dxegp.render.frame.vanilla.VanillaFrameInputs
import io.github.dxegp.render.temporal.D3D12RasterMotionCapture
import net.minecraft.client.renderer.RenderPipelines
import net.minecraft.client.renderer.oit.OitStage

internal enum class TransparencyGuideAvailability(val skipReason: String?) {
    COMPLETE(null),
    PREVIOUS_MOTION_AND_PROVENANCE_UNAVAILABLE("transparent previous motion and pixel provenance are unavailable"),
    OIT_MOTION_AND_PROVENANCE_UNAVAILABLE("transparent OIT motion and pixel provenance are unavailable"),
}

internal class WorldTransparencyGuides(
    val frame: VanillaFrameInputs,
    val blendedDraws: Boolean,
    val oitDraws: Boolean,
    uncoveredBlendedDraws: Boolean,
    unsupportedOitDraws: Boolean,
    oitCompositeMotionRecorded: Boolean,
) {
    val validateOitPixels = oitDraws && !unsupportedOitDraws && oitCompositeMotionRecorded

    val availability: TransparencyGuideAvailability = when {
        oitDraws && !validateOitPixels -> TransparencyGuideAvailability.OIT_MOTION_AND_PROVENANCE_UNAVAILABLE
        uncoveredBlendedDraws -> TransparencyGuideAvailability.PREVIOUS_MOTION_AND_PROVENANCE_UNAVAILABLE
        else -> TransparencyGuideAvailability.COMPLETE
    }

}

internal object WorldTransparencyCapture {
    private val compositeInputs by lazy {
        val materials = listOf(RenderPipelines.OIT_TERRAIN, RenderPipelines.OIT_TERRAIN_MULTIDRAW,
            RenderPipelines.OIT_CLOUDS, RenderPipelines.OIT_FLAT_CLOUDS, RenderPipelines.OIT_EYES,
            RenderPipelines.OIT_ENTITY, RenderPipelines.OIT_ENTITY_CULL, RenderPipelines.OIT_ENTITY_EMISSIVE,
            RenderPipelines.OIT_ENTITY_SHADOW, RenderPipelines.OIT_ITEM, RenderPipelines.OIT_TRANSLUCENT_BLOCK,
            RenderPipelines.OIT_PARTICLE, RenderPipelines.OIT_WEATHER, RenderPipelines.OIT_WORLD_BORDER,
            RenderPipelines.OIT_CRUMBLING)
        java.util.IdentityHashMap<com.mojang.renderpearl.api.pipeline.RenderPipeline, Unit>().apply {
            for (material in materials) for (stage in OitStage.entries) put(material.getPipeline(stage), Unit)
        }
    }
    private var frame: VanillaFrameInputs? = null
    private var collecting = false
    private var blendedDraws = false
    private var oitDraws = false
    private var unsupportedOitDraws = false
    private var oitCompositeDraws = 0
    private var oitCompositeMotionRecorded = false
    private var uncoveredBlendedDraws = false
    private var sealed: WorldTransparencyGuides? = null

    fun begin(value: VanillaFrameInputs) {
        check(frame == null) { "World transparency capture began before the previous frame retired" }
        frame = value
        collecting = true
        blendedDraws = false
        oitDraws = false
        unsupportedOitDraws = false
        oitCompositeDraws = 0
        oitCompositeMotionRecorded = false
        uncoveredBlendedDraws = false
        sealed = null
    }

    fun recordDraw(compiled: D3D12CompiledRenderPipeline, bindingSerialBeforeDraw: Long) {
        if (!collecting) return
        val pipeline = compiled.info()
        val pixelProducerRecorded = compiled.rasterMotionPso != 0L &&
            D3D12RasterMotionCapture.worldHistoryBindingSerial() > bindingSerialBeforeDraw
        when (pipeline.location) {
            RenderPipelines.OIT_COMPOSITE.location -> {
                oitCompositeDraws++
                oitCompositeMotionRecorded = oitCompositeDraws == 1 &&
                    pipeline === RenderPipelines.OIT_COMPOSITE && pixelProducerRecorded
            }
            RenderPipelines.OIT_DEPTH_BOUNDS_CULL.location,
            RenderPipelines.BLIT_DEPTH_BOUNDS.location,
            RenderPipelines.BLIT_DEPTH_DURING_DEPTH_BOUNDS.location,
            RenderPipelines.BLIT_DEPTH.location,
            RenderPipelines.INTEGRATE_DEPTH.location -> return
            else -> if ("OIT" in pipeline.shaderDefines.flags()) {
                oitDraws = true
                if (!compositeInputs.containsKey(pipeline)) unsupportedOitDraws = true
            } else if (pipeline.colorTargetStates.any { state ->
                    state != null && state.writeMask() != 0 && state.blendFunction().isPresent
                }) {
                blendedDraws = true
                if (!pixelProducerRecorded) uncoveredBlendedDraws = true
            }
        }
    }

    fun seal(value: VanillaFrameInputs) {
        check(frame === value && collecting) { "World transparency capture belongs to another frame" }
        sealed = WorldTransparencyGuides(value, blendedDraws, oitDraws, uncoveredBlendedDraws,
            unsupportedOitDraws, oitCompositeMotionRecorded)
        collecting = false
    }

    fun current(value: VanillaFrameInputs): WorldTransparencyGuides =
        checkNotNull(sealed?.takeIf { it.frame === value }) { "Display frame has no sealed transparency facts" }

    fun discard() {
        frame = null
        collecting = false
        sealed = null
    }
}

