package io.github.dxegp.render.frame.vanilla

import com.mojang.renderpearl.api.GpuFormat
import com.mojang.renderpearl.api.textures.GpuTexture
import io.github.dxegp.d3d12.command.D3D12CommandEncoderBackend
import io.github.dxegp.d3d12.ffi.MCDR_ABI
import io.github.dxegp.d3d12.ffi.MCDRLayout
import io.github.dxegp.d3d12.resource.D3D12GpuTexture
import io.github.dxegp.diagnostics.IllusionLogger
import io.github.dxegp.render.frameprep.MotionGuideCoverage
import io.github.dxegp.render.presentation.D3D12SceneDisplay
import io.github.dxegp.render.reconstruction.D3D12SrMask
import io.github.dxegp.render.reconstruction.ReconstructionFrameInputs
import io.github.dxegp.render.reconstruction.ReconstructionTiming
import io.github.dxegp.render.temporal.D3D12Velocity
import java.lang.foreign.MemoryLayout.PathElement.groupElement
import java.lang.foreign.MemorySegment
import net.minecraft.client.Minecraft

internal object VanillaWorldOutput : AutoCloseable {
    internal enum class SamplingGrid { CURRENT_RASTER, TEMPORAL_DISPLAY }
    private var owner: D3D12CommandEncoderBackend? = null
    private var exposure: D3D12GpuTexture? = null
    private var reconstructionOutput: D3D12GpuTexture? = null
    private val timing = ReconstructionTiming { "world output" }

    fun publishRaster(frame: VanillaFrameInputs, encoder: D3D12CommandEncoderBackend, color: D3D12GpuTexture) {
        val result = encoder.recordCommands { context ->
            MCDR_ABI.withFrameInput(MCDRLayout.PREPARED_FRAME) { input ->
                input.set(MCDRLayout.I32, Raster.schemaVersion, 2)
                input.set(MCDRLayout.I32, Raster.structSize, Raster.size.toInt())
                VanillaFrameWire.identity(input.asSlice(Raster.identity, FrameWireLayout.Identity.size), frame.identity)
                input.set(MCDRLayout.I64, Raster.historyGeneration, frame.historyGeneration)
                input.set(MCDRLayout.I32, Raster.availability, Raster.COLOR)
                input.set(MCDRLayout.I32, Raster.required, Raster.COLOR)
                input.set(MCDRLayout.I32, Raster.motionGuideCoverage, VanillaFrameWire.guideCoverage(MotionGuideCoverage.INVALID))
                input.set(MCDRLayout.I32, Raster.resetReasons, if (frame.previous == null) 1 else 0)
                input.bind(Raster.color, color.handle())
                MCDR_ABI.D3D12VanillaPublishPreparedFrame(context, input)
            }
        }
        check(result == 1) { "Raster output failed for ${frame.identity}: ${MCDR_ABI.D3D12LastError()}" }
    }

    fun record(frame: VanillaFrameInputs, encoder: D3D12CommandEncoderBackend): SamplingGrid {
        encoder.recordVelocityPass()
        val color = checkNotNull(Minecraft.getInstance().gameRenderer.mainRenderTarget().colorTexture as? D3D12GpuTexture)
        val depth = checkNotNull(ReconstructionFrameInputs.capturedDepth()) { "World output has no captured depth" }
        check(owner == null || owner === encoder) { "World output changed command owner" }
        if (owner == null) {
            encoder.retainUntilCommandsClosed(this)
            owner = encoder
        }
        val scene = checkNotNull(D3D12SceneDisplay.ensureTarget().colorTexture as? D3D12GpuTexture)
        val provider = frame.settings.reconstructionBackend != MCDR_ABI.SR_BACKEND_NONE
        val output = if (provider) {
            val previous = reconstructionOutput
            if (previous != null && !previous.isClosed() && previous.format == color.format &&
                previous.getWidth(0) == frame.displayWidth && previous.getHeight(0) == frame.displayHeight) previous
            else D3D12GpuTexture(
                GpuTexture.USAGE_TEXTURE_BINDING or GpuTexture.USAGE_RENDER_ATTACHMENT or
                    GpuTexture.USAGE_COPY_SRC or GpuTexture.USAGE_COPY_DST or D3D12GpuTexture.USAGE_STORAGE,
                "World reconstruction output", color.format, frame.displayWidth, frame.displayHeight, 1, 1,
            ).also {
                reconstructionOutput = it
                previous?.close()
            }
        } else null
        val exposureTarget = if (provider) exposure ?: D3D12GpuTexture(
            GpuTexture.USAGE_TEXTURE_BINDING or D3D12GpuTexture.USAGE_STORAGE,
            "World output exposure", GpuFormat.R32_FLOAT, 1, 1, 1, 1,
        ).also { exposure = it } else null
        // Reading the timestamp pool submits a separate list and waits for the queue every 120 samples.
        val measure = IllusionLogger.debugEnabled()
        val tracked = measure && timing.writeGpuFront(encoder)
        val started = if (measure) System.nanoTime() else 0L
        try {
            encoder.recordCommands { context ->
                val result = MCDR_ABI.withFrameInput(MCDRLayout.WORLD_OUTPUT_INPUT) { input ->
                    input.set(MCDRLayout.I32, Offsets.schemaVersion, 3)
                    input.set(MCDRLayout.I32, Offsets.structSize, Offsets.size.toInt())
                    input.set(MCDRLayout.F32, Offsets.dlssPostSharpness, frame.settings.dlssPostSharpness)
                    VanillaFrameWire.identity(input.asSlice(Offsets.identity, FrameWireLayout.Identity.size), frame.identity)
                    val motion = D3D12Velocity.currentHandle()
                    input.set(MCDRLayout.I32, Offsets.motionCoverage,
                        VanillaFrameWire.motionCoverage(D3D12Velocity.motionCoverage()))
                    input.set(MCDRLayout.I32, Offsets.motionGuideCoverage,
                        VanillaFrameWire.guideCoverage(D3D12Velocity.motionGuideCoverage()))
                    input.bind(Offsets.color, color.handle())
                    input.bind(Offsets.depth, depth.handle())
                    input.bind(Offsets.motion, motion)
                    input.bind(Offsets.exposure, exposureTarget?.handle() ?: 0L)
                    input.bind(Offsets.reconstructionOutput, output?.handle() ?: 0L)
                    input.bind(Offsets.scene, scene.handle())
                    if (provider && frame.settings.providerMasks && frame.previous != null && motion != 0L) {
                        val masks = input.asSlice(Offsets.masks, MCDRLayout.PROVIDER_MASK_INPUT.byteSize())
                        D3D12SrMask.writeWorldOutputInputs(encoder, masks, frame, color, depth, motion)
                    }
                    MCDR_ABI.D3D12VanillaPrepareWorldOutput(context, input)
                }
                check(result == 1) { "World output failed for ${frame.identity}: ${MCDR_ABI.D3D12LastError()}" }
            }
        } finally {
            if (tracked) timing.writeGpuBack(encoder)
        }
        if (measure) timing.recordCost(System.nanoTime() - started, 0)
        val lens = frame.current.perspective
        val providerCameraValid = lens != null && lens.nearPlane.isFinite() && lens.farPlane.isFinite() &&
            lens.verticalFovRadians.isFinite() && lens.nearPlane > 0f && lens.farPlane > lens.nearPlane &&
            lens.verticalFovRadians > 0f && lens.verticalFovRadians < Math.PI
        val motion = D3D12Velocity.currentHandle()
        return if (frame.previous != null && motion != 0L &&
            (provider && providerCameraValid || !provider && frame.settings.antiAliasing == 2))
            SamplingGrid.TEMPORAL_DISPLAY else SamplingGrid.CURRENT_RASTER
    }

    private fun MemorySegment.bind(offset: Long, handle: Long) {
        if (handle == 0L) return
        set(MCDRLayout.PTR, offset + FrameWireLayout.Binding.resource, MemorySegment.ofAddress(handle))
        set(MCDRLayout.I32, offset + FrameWireLayout.Binding.subresourceCount, 1)
    }

    private object Raster {
        const val COLOR = 1
        private val layout = MCDRLayout.PREPARED_FRAME
        val size = layout.byteSize()
        val schemaVersion = layout.byteOffset(groupElement("schemaVersion"))
        val structSize = layout.byteOffset(groupElement("structSize"))
        val identity = layout.byteOffset(groupElement("identity"))
        val historyGeneration = layout.byteOffset(groupElement("historyGeneration"))
        val availability = layout.byteOffset(groupElement("availability"))
        val required = layout.byteOffset(groupElement("required"))
        val motionGuideCoverage = layout.byteOffset(groupElement("motionGuideCoverage"))
        val resetReasons = layout.byteOffset(groupElement("resetReasons"))
        val color = layout.byteOffset(groupElement("color"))
    }

    private object Offsets {
        private val layout = MCDRLayout.WORLD_OUTPUT_INPUT
        val size = layout.byteSize()
        val schemaVersion = layout.byteOffset(groupElement("schemaVersion"))
        val structSize = layout.byteOffset(groupElement("structSize"))
        val identity = layout.byteOffset(groupElement("identity"))
        val dlssPostSharpness = layout.byteOffset(groupElement("dlssPostSharpness"))
        val motionCoverage = layout.byteOffset(groupElement("motionCoverage"))
        val motionGuideCoverage = layout.byteOffset(groupElement("motionGuideCoverage"))
        val color = layout.byteOffset(groupElement("color"))
        val depth = layout.byteOffset(groupElement("depth"))
        val motion = layout.byteOffset(groupElement("motion"))
        val exposure = layout.byteOffset(groupElement("exposure"))
        val reconstructionOutput = layout.byteOffset(groupElement("reconstructionOutput"))
        val scene = layout.byteOffset(groupElement("scene"))
        val masks = layout.byteOffset(groupElement("masks"))
    }

    override fun close() {
        reconstructionOutput?.close()
        reconstructionOutput = null
        exposure?.close()
        exposure = null
        owner = null
    }
}
