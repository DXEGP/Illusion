package io.github.dxegp.render.frame.vanilla

import com.mojang.blaze3d.pipeline.RenderTarget
import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.renderpearl.api.GpuFormat
import io.github.dxegp.d3d12.ffi.FrameProgramsException
import io.github.dxegp.d3d12.ffi.FrameProgramsFailure
import io.github.dxegp.d3d12.ffi.MCDR_ABI
import io.github.dxegp.d3d12.ffi.DisplayFrameSettlement
import io.github.dxegp.d3d12.ffi.DisplayPresentOutcome
import io.github.dxegp.d3d12.ffi.DisplaySubmissionState
import io.github.dxegp.diagnostics.D3D12FrameStats
import io.github.dxegp.d3d12.resource.D3D12GpuTextureView
import io.github.dxegp.render.antialiasing.D3D12TAA
import io.github.dxegp.render.presentation.D3D12GUISplit
import io.github.dxegp.render.presentation.D3D12SceneDisplay
import io.github.dxegp.render.presentation.LateWorldTargets
import io.github.dxegp.render.presentation.display.DisplayFrameSubmission
import io.github.dxegp.render.presentation.display.WorldTransparencyCapture
import io.github.dxegp.render.presentation.viewmodel.D3D12ViewmodelInputs
import io.github.dxegp.render.reconstruction.D3D12SrMask
import io.github.dxegp.render.reconstruction.dlss.DeepLearningSuperSampling
import io.github.dxegp.render.antialiasing.D3D12AntiAliasing
import io.github.dxegp.render.antialiasing.D3D12PostSharpen
import io.github.dxegp.render.reconstruction.ReconstructionFrameInputs
import io.github.dxegp.render.config.RenderConfiguration
import io.github.dxegp.render.vrs.D3D12ShadingRateImage
import io.github.dxegp.render.temporal.D3D12RasterMotion
import io.github.dxegp.render.temporal.D3D12Temporal
import io.github.dxegp.render.temporal.RecordedLevelProjection
import io.github.dxegp.render.frameprep.FrameInputCoordinates
import io.github.dxegp.d3d12.device.D3D12Device
import io.github.dxegp.diagnostics.D3D12RenderProf
import io.github.dxegp.d3d12.command.D3D12CommandEncoderBackend
import io.github.dxegp.d3d12.resource.D3D12GpuTexture
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.LevelTargetBundle
import net.minecraft.client.renderer.state.level.CameraRenderState
import net.minecraft.client.renderer.state.GameRenderState
import org.joml.Vector4f

object VanillaFrameCoordinator {
    private data class PendingPresentedFrame(
        val frame: VanillaFrameInputs?,
        val commandFenceValue: Long? = null,
    )

    private const val SCHEMA_VERSION = 2
    private val phaseMachine = VanillaFramePhaseMachine()
    private var observedWorld: Any? = null
    private var worldEpoch = 0L
    private var lastResourceIdentity: Any? = null
    private var lastDepthIdentity: Any? = null
    private var lastDisplayIdentity: Any? = null
    private var lastWidth = 0
    private var lastHeight = 0
    private var lastDisplayWidth = 0
    private var lastDisplayHeight = 0
    private var lastResourceWorldEpoch = 0L
    private var realFrameId = 0L
    private var resourceVersion = 0L
    private var hadWorldFrame = false
    private var frameColorHandle = 0L
    private var frameDepthHandle = 0L
    private var frameInputs: VanillaFrameInputs? = null
    private var recordedWorldFrame: VanillaFrameInputs? = null
    private var presentedWorldFrame: VanillaFrameInputs? = null
    private var pendingPresentedFrame: PendingPresentedFrame? = null
    private var previousPresentationDeferred = false
    private var consumedPresentSerial = 0L
    private var commandOwner: D3D12CommandEncoderBackend? = null
    private val commandLifetime = AutoCloseable {
        pendingPresentedFrame = null
        recordedWorldFrame = null
        presentedWorldFrame = null
        previousPresentationDeferred = false
        consumedPresentSerial = 0L
        commandOwner = null
        D3D12ViewmodelInputs.invalidate()
    }
    // Borrowed for this recording only. GameRenderer owns the attachments and clears GUI depth.
    internal var directRasterTarget: RenderTarget? = null
        private set
    private var displayFrameStarted = false
    private var resourceReload: ResourceReload? = null

    internal fun currentFrame(): VanillaFrameInputs? = frameInputs
    internal fun latestRecordedWorldFrame(): VanillaFrameInputs? = recordedWorldFrame?.takeIf {
        it.world === Minecraft.getInstance().level
    }
    internal fun latestPresentedWorldFrame(): VanillaFrameInputs? = presentedWorldFrame?.takeIf {
        it.world === Minecraft.getInstance().level
    }
    internal fun currentIdentity(): VanillaFrameIdentity? = frameInputs?.identity
    internal fun currentResourceVersion(): Long? = frameInputs?.identity?.resourceVersion

    internal fun prepareResourceReload(): ResourceReload {
        RenderSystem.assertOnRenderThread()
        if (!displayFrameStarted) D3D12Device.sharedCommandEncoder()?.let(::settlePreviousDisplayFrame)
        if (resourceReload != null || displayFrameStarted || frameInputs != null ||
            phaseMachine.phase != VanillaFramePhase.IDLE) {
            throw FrameProgramsException(
                FrameProgramsFailure.BUSY, "prepare", null,
                "Shader reload requires a retired display frame")
        }
        return ResourceReload(Math.incrementExact(resourceVersion)).also { resourceReload = it }
    }

    internal class ResourceReload internal constructor(private val nextVersion: Long) : AutoCloseable {
        internal fun publish() {
            resourceVersion = nextVersion
            presentedWorldFrame = null
            D3D12ViewmodelInputs.invalidate()
            resourceReload = null
        }

        override fun close() {
            if (resourceReload === this) resourceReload = null
        }
    }

    internal fun beginDisplayFrame(state: GameRenderState) {
        check(resourceReload == null) { "Display frame cannot begin during shader publication" }
        check(!displayFrameStarted) { "Display frame started before the previous frame retired" }
        val renderer = Minecraft.getInstance().gameRenderer
        val target = renderer.mainRenderTarget()
        val window = state.windowRenderState
        val resizing = target.width != window.width || target.height != window.height
        D3D12Device.sharedCommandEncoder()?.let { previousEncoder ->
            val stable = !resizing && RenderConfiguration.canPrepareNextRecording()
            if (stable) previousEncoder.nativeHandle()
            val settings = RenderConfiguration.applied().settings
            previousPresentationDeferred = stable && pendingPresentedFrame?.commandFenceValue != null &&
                !settings.temporalEnabled && settings.antiAliasing != D3D12AntiAliasing.DLAA
            if (!previousPresentationDeferred) settlePreviousDisplayFrame(previousEncoder)
        }
        if (resizing) {
            renderer.resize(window.width, window.height)
        }
        RenderConfiguration.applyPendingAtFrameStart()
        RenderSystem.getDevice().createCommandEncoder()
        val encoder = checkNotNull(D3D12Device.sharedCommandEncoder()) { "Display frame has no command encoder" }
        check(commandOwner == null || commandOwner === encoder) { "Display frames changed command owner" }
        if (commandOwner == null) {
            encoder.retainUntilCommandsClosed(commandLifetime)
            commandOwner = encoder
        }
        val began = try {
            encoder.recordCommands { ctx ->
                if (previousPresentationDeferred) MCDR_ABI.D3D12BeginIndependentDisplayFrame(ctx) == 1
                else MCDR_ABI.D3D12BeginDisplayFrame(ctx) == 1
            }
        } catch (failure: Throwable) {
            abortFailedDisplayBegin(encoder, failure)
            throw failure
        }
        if (!began) {
            val detail = MCDR_ABI.D3D12LastError().ifEmpty { "native display frame start failed" }
            val failure = IllegalStateException("Could not begin display frame: $detail")
            abortFailedDisplayBegin(encoder, failure)
            throw failure
        }
        displayFrameStarted = true
        val applied = RenderConfiguration.applied()
        val main = renderer.mainRenderTarget()
        if (state.shouldRenderLevel && !applied.settings.temporalEnabled &&
            applied.settings.antiAliasing == D3D12AntiAliasing.OFF && applied.renderScalePercent == 100 &&
            applied.renderWidth == window.width && applied.renderHeight == window.height &&
            applied.displayWidth == window.width && applied.displayHeight == window.height &&
            main.width == window.width && main.height == window.height && main.hasDepth() &&
            main.colorTexture?.format == GpuFormat.RGBA8_UNORM) {
            directRasterTarget = main
        } else {
            D3D12GUISplit.beginFrame(if (state.shouldRenderLevel) Vector4f(0f, 0f, 0f, 0f) else state.guiRenderState.clearColorOverride)
        }
    }

    private fun abortFailedDisplayBegin(encoder: D3D12CommandEncoderBackend, failure: Throwable) {
        try {
            finishOverlappedPresentation()
            check(encoder.abortDisplayFrame()) {
                "Could not abort failed display frame: ${MCDR_ABI.D3D12LastError()}"
            }
        } catch (cleanup: Throwable) {
            failure.addSuppressed(cleanup)
        }
    }

    internal fun isRasterPassActive(): Boolean = when (phaseMachine.phase) {
        VanillaFramePhase.WORLD_STARTED,
        VanillaFramePhase.RECORDING,
        VanillaFramePhase.OPAQUE_READY,
        VanillaFramePhase.OPAQUE_POST,
        VanillaFramePhase.WORLD_READY,
        VanillaFramePhase.WORLD_POST -> true
        VanillaFramePhase.IDLE,
        VanillaFramePhase.GUI_READY,
        VanillaFramePhase.GUI_COMPLETED -> false
    }

    internal fun isCurrentWorldTarget(colorHandle: Long, depthHandle: Long): Boolean =
        phaseMachine.identity != null && colorHandle != 0L && depthHandle != 0L &&
            frameColorHandle == colorHandle && frameDepthHandle == depthHandle

    internal fun <T> recordDeclaredPresentationPass(
        pass: Int,
        uses: List<MCDR_ABI.VanillaResourceUse>,
        action: () -> T,
    ): T {
        val encoder = D3D12Device.sharedCommandEncoder()
            ?: return action()
        return encoder.recordCommands { ctx ->
            declaredPass(ctx, pass, uses, action = action)
        }
    }

    internal fun <T> declaredPass(
        ctx: Long,
        pass: Int,
        uses: List<MCDR_ABI.VanillaResourceUse>,
        graphicsEffects: Int = 3,
        action: () -> T,
    ): T {
        if (phaseMachine.identity == null) return action()
        try {
            val token = MCDR_ABI.D3D12VanillaBeginDeclaredPass(ctx, pass, uses, graphicsEffects)
            check(token != 0L) { "Declared pass returned a null token" }
            val result = action()
            check(MCDR_ABI.D3D12VanillaFinishDeclaredPass(ctx, token)) {
                "Declared pass commit failed: ${MCDR_ABI.D3D12LastError()}"
            }
            return result
        } catch (failure: Throwable) {
            abortActiveFrame(failure)
            throw failure
        }
    }

    internal fun beginWorldRender(cameraState: CameraRenderState) {
        check(displayFrameStarted) { "World render has no active display frame" }
        check(frameInputs == null && phaseMachine.phase == VanillaFramePhase.IDLE) {
            "World render started before the previous frame finished"
        }
        val minecraft = Minecraft.getInstance()
        val world = checkNotNull(minecraft.level) { "World render has no world" }
        val receipt = checkNotNull(D3D12Temporal.recordedLevelProjection()) {
            "World render has no successfully recorded level projection"
        }
        check(receipt.world === world && receipt.frameTimeNanos == D3D12Temporal.renderFrameTimeNanos &&
            receipt.historyGeneration == D3D12Temporal.historyGeneration) {
            "World render projection belongs to another frame"
        }
        if (world !== observedWorld) {
            if (observedWorld != null) invalidateReconstructionInputs()
            observedWorld = world
            worldEpoch++
            recordedWorldFrame = null
            presentedWorldFrame = null
        }
        val target = minecraft.gameRenderer.mainRenderTarget()
        val color = (target.colorTextureView as? D3D12GpuTextureView)?.texture() as? D3D12GpuTexture
            ?: error("World frame requires a D3D12 color attachment")
        val depth = target.depthTexture as? D3D12GpuTexture
            ?: error("World frame requires a D3D12 depth attachment")
        check(!color.isClosed() && !depth.isClosed()) { "World frame attachment is closed" }
        val width = color.getWidth(0)
        val height = color.getHeight(0)
        check(width > 0 && height > 0 && depth.getWidth(0) == width && depth.getHeight(0) == height &&
            receipt.width == width && receipt.height == height) {
            "Recorded projection extent differs from world attachments"
        }
        val display = if (directRasterTarget != null) {
            check(directRasterTarget === target && target.colorTexture === color) {
                "Raster target changed after display frame start"
            }
            color
        } else {
            D3D12SceneDisplay.ensureTarget().getColorTexture() as? D3D12GpuTexture
                ?: error("World frame requires a D3D12 scene display attachment")
        }
        check(!display.isClosed()) { "World frame display attachment is closed" }
        val displayWidth = display.getWidth(0)
        val displayHeight = display.getHeight(0)
        check(displayWidth > 0 && displayHeight > 0) { "World frame display extent is empty" }
        val applied = RenderConfiguration.applied()
        check(applied.version > 0 && applied.renderWidth == width && applied.renderHeight == height &&
            applied.displayWidth == displayWidth && applied.displayHeight == displayHeight) {
            "World attachments differ from applied configuration ${applied.version}"
        }
        val selected = applied.settings
        val settings = VanillaFrameSettings(selected.antiAliasing, selected.srBackend.id,
            applied.renderScalePercent, selected.jitterEnabled, selected.jitterSamples,
            selected.sharpness / 100.0f, selected.providerMasks,
            if (selected.antiAliasing == D3D12AntiAliasing.DLAA) 4 else selected.dlssQuality,
            DeepLearningSuperSampling.renderPreset(selected.dlssPreset), selected.frameGenerationBackend,
            if (!selected.frameGenerationEnabled) 0 else if (selected.frameGenerationFrames == 0) 2 else 1,
            selected.frameGenerationFrames.coerceAtLeast(1), D3D12TAA.BLEND,
            D3D12PostSharpen.taaAmount, D3D12PostSharpen.amount)
        val resourceIdentity = target.colorTextureView
        if (resourceIdentity !== lastResourceIdentity || target.depthTexture !== lastDepthIdentity ||
            display !== lastDisplayIdentity ||
            width != lastWidth || height != lastHeight || displayWidth != lastDisplayWidth ||
            displayHeight != lastDisplayHeight || lastResourceWorldEpoch != worldEpoch) {
            lastResourceIdentity = resourceIdentity
            lastDepthIdentity = target.depthTexture
            lastDisplayIdentity = display
            lastWidth = width
            lastHeight = height
            lastDisplayWidth = displayWidth
            lastDisplayHeight = displayHeight
            lastResourceWorldEpoch = worldEpoch
            resourceVersion = Math.incrementExact(resourceVersion)
        }
        check(realFrameId < Long.MAX_VALUE) { "Real frame sequence exhausted" }
        realFrameId += 1L
        val identity = VanillaFrameIdentity(
            SCHEMA_VERSION,
            worldEpoch,
            realFrameId,
            applied.version,
            resourceVersion.coerceAtLeast(1L),
            width,
            height,
        )
        val view = cameraState.viewRotationMatrix.get(FloatArray(16))
        val baseProjection = cameraState.projectionMatrix.get(FloatArray(16))
        val planes = FrameInputCoordinates.depthPlanes(baseProjection)
        val verticalFov = 2.0 * kotlin.math.atan(1.0 / baseProjection[5].toDouble())
        val perspective = if (!cameraState.isPanoramicMode && planes != null &&
            verticalFov.isFinite() && verticalFov > 0.0 && verticalFov < Math.PI) {
            VanillaPerspective(planes[0], planes[1], verticalFov.toFloat())
        } else null
        val current = VanillaCamera(cameraState.pos.x, cameraState.pos.y, cameraState.pos.z,
            cameraState.yRot, cameraState.xRot, cameraState.isPanoramicMode,
            receipt.jitterX, receipt.jitterY, perspective, receipt.projection(), receipt.rasterProjection(), view)
        val previousFrame = presentedWorldFrame?.takeIf {
            !previousPresentationDeferred &&
            it.world === world && it.identity.realFrameId == identity.realFrameId - 1L &&
                it.identity.worldEpoch == identity.worldEpoch && it.identity.configVersion == identity.configVersion &&
                it.identity.resourceVersion == identity.resourceVersion && it.historyGeneration == receipt.historyGeneration &&
                it.current.panoramic == current.panoramic && (it.current.perspective == null) == (perspective == null)
        }
        val frameDeltaMs = previousFrame?.let {
            ((receipt.frameTimeNanos - it.frameTimeNanos).toDouble() / 1_000_000.0).toFloat()
        } ?: 0.0f
        check(frameDeltaMs.isFinite() && frameDeltaMs >= 0.0f) { "World frame time moved backwards" }
        frameInputs = VanillaFrameInputs(identity, world, receipt.frameTimeNanos, receipt.historyGeneration,
            receipt.jitterPhaseIndex, displayWidth, displayHeight, frameDeltaMs, settings, current, previousFrame?.current)
        frameColorHandle = color.handle()
        frameDepthHandle = depth.handle()
        try {
            check(phaseMachine.begin(identity)) { "Could not begin world frame ${identity.realFrameId}" }
            val inputs = checkNotNull(frameInputs)
            hadWorldFrame = true
            if (directRasterTarget == null) WorldTransparencyCapture.begin(inputs)
            if (inputs.settings.reconstructionBackend == MCDR_ABI.SR_BACKEND_DLSS ||
                (inputs.settings.frameGenerationBackend == MCDR_ABI.FG_BACKEND_DLSSG &&
                    inputs.settings.frameGenerationMode != 0)) {
                DeepLearningSuperSampling.pclFrameBegin()
            }
            recordNativeFrame { ctx -> VanillaFrameWire.begin(ctx, inputs) }
            D3D12ShadingRateImage.prepareFrame()
            val encoder = checkNotNull(D3D12Device.sharedCommandEncoder())
            D3D12RasterMotion.begin(encoder, identity, frameColorHandle, frameDepthHandle)
        } catch (failure: Throwable) {
            abortActiveFrame(failure)
            throw failure
        }
    }

    internal fun levelProjectionRecorded(receipt: RecordedLevelProjection) {
        val frame = frameInputs ?: return
        if (phaseMachine.phase == VanillaFramePhase.GUI_READY) return
        val camera = frame.current
        if (receipt.world !== frame.world || receipt.frameTimeNanos != frame.frameTimeNanos ||
            receipt.width != frame.identity.width || receipt.height != frame.identity.height ||
            receipt.historyGeneration != frame.historyGeneration || receipt.jitterPhaseIndex != frame.jitterPhaseIndex ||
            receipt.jitterX != camera.jitterX || receipt.jitterY != camera.jitterY ||
            !receipt.projection().contentEquals(camera.projection()) ||
            !receipt.rasterProjection().contentEquals(camera.rasterProjection())) {
            val failure = IllegalStateException("Level projection changed during a frozen world frame")
            abortActiveFrame(failure)
            throw failure
        }
    }

    private fun commitWorldRender() {
        val frame = checkNotNull(frameInputs) { "World render completed without frame inputs" }
        check((phaseMachine.phase == VanillaFramePhase.WORLD_READY || phaseMachine.phase == VanillaFramePhase.WORLD_POST) &&
            phaseMachine.identity == frame.identity) {
            "World render completed before world inputs were recorded"
        }
        recordedWorldFrame = frame
    }

    internal fun abortWorldRender(failure: Throwable) {
        pendingPresentedFrame = pendingPresentedFrame?.copy(frame = null)
        abortActiveFrame(failure)
    }

    @JvmStatic
    fun worldPassStarted() {
        val inputs = checkNotNull(frameInputs) { "World pass has no frozen camera frame" }
        val frame = inputs.identity
        try {
            check(phaseMachine.mainPassStarted(frame)) {
                "World main pass started out of order: ${phaseMachine.phase}"
            }
            val target = Minecraft.getInstance().gameRenderer.mainRenderTarget()
            val color = checkNotNull((target.colorTextureView as? D3D12GpuTextureView)?.texture() as? D3D12GpuTexture)
            val depth = checkNotNull(target.depthTexture as? D3D12GpuTexture)
            check(color.handle() == frameColorHandle && depth.handle() == frameDepthHandle &&
                color.getWidth(0) == frame.width && color.getHeight(0) == frame.height) {
                "World attachments changed after camera freeze"
            }
            D3D12RenderProf.markGpu(D3D12RenderProf.GpuPoint.WORLD)
        } catch (failure: Throwable) {
            abortActiveFrame(failure)
            throw failure
        }
    }

    @JvmStatic
    fun worldPassCompleted(targets: LevelTargetBundle) {
        if (directRasterTarget != null) return
        val frame = phaseMachine.identity ?: run {
            D3D12SrMask.invalidateCapture()
            return
        }
        check(phaseMachine.phase == VanillaFramePhase.RECORDING || phaseMachine.phase == VanillaFramePhase.OPAQUE_POST) {
            "World pass completed out of order: ${phaseMachine.phase}"
        }
        try {
            val views = targets.transmittance.mapNotNull { handle ->
                runCatching { handle.get().colorTextureView as? D3D12GpuTextureView }.getOrNull()
            }
            D3D12SrMask.captureTransmittance(
                views.toTypedArray(), frame.worldEpoch, frame.realFrameId, frame.resourceVersion,
            )
        } catch (failure: Throwable) {
            abortActiveFrame(failure)
            throw failure
        }
    }

    @JvmStatic
    fun beforeDisplayScene() {
        val inputs = checkNotNull(frameInputs) { "World completion has no frame inputs" }
        val frame = inputs.identity
        check(phaseMachine.phase == VanillaFramePhase.RECORDING || phaseMachine.phase == VanillaFramePhase.OPAQUE_POST) {
            "World completed out of order: ${phaseMachine.phase}"
        }
        try {
            if (directRasterTarget == null) WorldTransparencyCapture.seal(inputs)
            val encoder = checkNotNull(D3D12Device.sharedCommandEncoder())
            D3D12RasterMotion.end(encoder)
            recordNativeFrame { ctx -> VanillaFrameWire.worldReady(ctx, frame) }
            check(phaseMachine.worldReady(frame))
            if (directRasterTarget == null) ReconstructionFrameInputs.capture(encoder, Minecraft.getInstance())
            else D3D12ShadingRateImage.captureWorldDepth(encoder)
            commitWorldRender()
            check(phaseMachine.worldPostStarted(frame))
            D3D12SceneDisplay.prepareWorldOutput(inputs)
            LateWorldTargets.restoreWorldProjection()
        } catch (failure: Throwable) {
            abortActiveFrame(failure)
            throw failure
        }
    }

    @JvmStatic
    fun worldPassAborted(failure: Throwable?) {
        abortActiveFrame(failure)
    }

    private fun abortActiveFrame(failure: Throwable?) {
        try {
            retireUnpresentedFrame()
        } catch (cleanup: Throwable) {
            if (failure == null) throw cleanup
            failure.addSuppressed(cleanup)
        }
    }

    @JvmStatic
    fun beforeGui() {
        try {
            if (phaseMachine.phase == VanillaFramePhase.IDLE) {
                D3D12RasterMotion.end(checkNotNull(D3D12Device.sharedCommandEncoder()))
                D3D12RasterMotion.discard()
                recordedWorldFrame = null
                presentedWorldFrame = null
                frameInputs = null
                if (hadWorldFrame) {
                    invalidateReconstructionInputs()
                    hadWorldFrame = false
                }
                D3D12GUISplit.resetForNoWorld()
                D3D12SceneDisplay.discardFrame()
                D3D12ViewmodelInputs.invalidate()
                D3D12SrMask.invalidateCapture()
                D3D12GUISplit.prepareForGui()
                return
            }
            check(phaseMachine.phase == VanillaFramePhase.WORLD_POST) {
                "Invalid world-post phase ${phaseMachine.phase}"
            }
            val inputs = checkNotNull(frameInputs)
            val frame = inputs.identity
            D3D12SceneDisplay.sealScene(inputs)
            DeepLearningSuperSampling.pclRenderSubmitStart()
            D3D12GUISplit.prepareForGui()
            recordNativeFrame { ctx -> VanillaFrameWire.guiReady(ctx, frame) }
            check(phaseMachine.guiReady(frame))
            DisplayFrameSubmission.prepare(inputs)
        } catch (failure: Throwable) {
            abortActiveFrame(failure)
            throw failure
        }
    }

    @JvmStatic
    fun afterGui() {
        D3D12GUISplit.completeGui()
        try {
            if (phaseMachine.phase != VanillaFramePhase.IDLE) {
                val inputs = checkNotNull(frameInputs)
                check(phaseMachine.guiCompleted(inputs.identity)) { "GUI completed out of order: ${phaseMachine.phase}" }
                DisplayFrameSubmission.submit(inputs)
            }
            D3D12GUISplit.composeDisplay()
            D3D12GUISplit.saveScreenshots()
            D3D12RasterMotion.end(checkNotNull(D3D12Device.sharedCommandEncoder()))
        } catch (failure: Throwable) {
            abortActiveFrame(failure)
            throw failure
        }
    }

    internal fun finishOverlappedPresentation() {
        if (!previousPresentationDeferred) return
        val encoder = checkNotNull(commandOwner)
        settlePreviousDisplayFrame(encoder)
    }

    internal fun stageSubmittedDisplayFrame() {
        if (!displayFrameStarted) return
        check(pendingPresentedFrame == null) { "Previous display presentation has not settled" }
        val frame = frameInputs
        pendingPresentedFrame = PendingPresentedFrame(frame)
        displayFrameStarted = false
        D3D12Temporal.onDisplayFrameRetired()
        clearDisplayRecording()
    }

    internal fun retireSubmittedDisplayFrame(context: Long, commandFence: Long) {
        val pending = pendingPresentedFrame ?: return
        if (pending.commandFenceValue != null) return
        check(commandFence > 0L) { "Display retirement has no submitted fence" }
        check(MCDR_ABI.D3D12VanillaResetFrame(context) == 1) {
            "Could not retire submitted display frame: ${MCDR_ABI.D3D12LastError()}"
        }
        pendingPresentedFrame = pending.copy(commandFenceValue = commandFence)
    }

    internal fun discardRejectedDisplayFrame() {
        val pending = pendingPresentedFrame ?: return
        if (pending.commandFenceValue != null) return
        pendingPresentedFrame = null
    }

    internal fun retireUnpresentedFrame() {
        if (!displayFrameStarted) return
        recordedWorldFrame = null
        presentedWorldFrame = null
        hadWorldFrame = false
        try {
            val encoder = checkNotNull(D3D12Device.sharedCommandEncoder()) { "Display retirement has no command encoder" }
            encoder.abortWorldRenderPassState()
            D3D12ViewmodelInputs.invalidate()
            D3D12RasterMotion.end(encoder)
            finishOverlappedPresentation()
            check(encoder.abortDisplayFrame()) {
                "Could not abort display frame: ${MCDR_ABI.D3D12LastError()}"
            }
            displayFrameStarted = false
            D3D12Temporal.onDisplayFrameRetired()
            check(pendingPresentedFrame == null) { "Previous display presentation has not settled" }
            val outcome = settlePreviousDisplayFrame(encoder)
            check(outcome == DisplayPresentOutcome.CANCELLED || outcome == DisplayPresentOutcome.NOT_CALLED) {
                "Unexpected receipt for unpresented frame: $outcome"
            }
        } finally {
            clearDisplayRecording()
        }
    }

    private fun clearDisplayRecording() {
        directRasterTarget = null
        D3D12SrMask.invalidateCapture()
        D3D12GUISplit.discardFrame()
        D3D12SceneDisplay.discardFrame()
        LateWorldTargets.discardFrame()
        DisplayFrameSubmission.discardFrame()
        WorldTransparencyCapture.discard()
        frameColorHandle = 0L
        frameDepthHandle = 0L
        frameInputs = null
        ReconstructionFrameInputs.invalidate()
        phaseMachine.finish()
        D3D12RasterMotion.discard()
    }

    private fun settlePreviousDisplayFrame(encoder: D3D12CommandEncoderBackend): DisplayPresentOutcome? {
        val settings = pendingPresentedFrame?.frame?.settings
        val timeoutMs = if (settings?.frameGenerationBackend == MCDR_ABI.FG_BACKEND_DLSSG &&
            settings.frameGenerationMode != 0) 15_000L else 2_000L
        return when (val settled = encoder.settleDisplayPresentation(timeoutMs)) {
            DisplayFrameSettlement.Empty -> {
                check(pendingPresentedFrame == null) { "Display candidate has no native presentation result" }
                null
            }
            is DisplayFrameSettlement.TimedOut -> error(
                "Display presentation remains pending: serial=${settled.receipt.serial}")
            is DisplayFrameSettlement.SubmissionUnknown -> error(
                "Display submission ownership remains unknown: serial=${settled.receipt.serial}")
            is DisplayFrameSettlement.Completed -> {
                val receipt = settled.receipt
                check(receipt.serial > consumedPresentSerial) { "Display presentation result was already consumed" }
                consumedPresentSerial = receipt.serial
                val pending = pendingPresentedFrame
                val deferred = previousPresentationDeferred
                pendingPresentedFrame = null
                previousPresentationDeferred = false
                if (receipt.submission == DisplaySubmissionState.SUBMITTED && pending?.commandFenceValue != null) {
                    check(receipt.commandFenceValue == pending.commandFenceValue) { "Display command fence changed" }
                }
                val frame = pending?.frame
                val matches = pending != null && frame != null && frame.world === Minecraft.getInstance().level &&
                    receipt.worldEpoch == frame.identity.worldEpoch && receipt.realFrameId == frame.identity.realFrameId &&
                    receipt.configVersion == frame.identity.configVersion &&
                    receipt.resourceVersion == frame.identity.resourceVersion &&
                    receipt.historyGeneration == frame.historyGeneration &&
                    receipt.historyGeneration == D3D12Temporal.historyGeneration &&
                    receipt.commandFenceValue == pending.commandFenceValue
                if (receipt.outcome == DisplayPresentOutcome.SUCCEEDED) {
                    check(receipt.dxgiStatusValid && receipt.dxgiStatus == 0 &&
                        receipt.submission == DisplaySubmissionState.SUBMITTED) { "Invalid successful display receipt" }
                    D3D12FrameStats.onFramePresented(receipt.outputFrameCount)
                }
                check(receipt.outcome != DisplayPresentOutcome.FAILED && receipt.outcome != DisplayPresentOutcome.UNKNOWN) {
                    "Display presentation failed: serial=${receipt.serial} status=${receipt.dxgiStatus}"
                }
                if (deferred) return receipt.outcome
                if (matches && receipt.outcome == DisplayPresentOutcome.SUCCEEDED) {
                    presentedWorldFrame = frame
                    D3D12ViewmodelInputs.publishPresented(checkNotNull(frame))
                } else {
                    presentedWorldFrame = null
                    D3D12ViewmodelInputs.invalidate()
                }
                receipt.outcome
            }
        }
    }

    internal fun closeDisplayFrames() {
        pendingPresentedFrame = pendingPresentedFrame?.copy(frame = null)
        retireUnpresentedFrame()
        D3D12Device.sharedCommandEncoder()?.let(::settlePreviousDisplayFrame)
        recordedWorldFrame = null
        presentedWorldFrame = null
        D3D12ViewmodelInputs.invalidate()
    }

    private fun recordNativeFrame(action: (Long) -> Int): Boolean {
        val encoder = checkNotNull(D3D12Device.sharedCommandEncoder()) { "World frame has no command encoder" }
        val result = encoder.recordCommands(action)
        check(result == 1) { "Native frame phase rejected: $result; ${MCDR_ABI.D3D12LastError()}" }
        return true
    }

    private fun invalidateReconstructionInputs() {
        val encoder = checkNotNull(D3D12Device.sharedCommandEncoder())
        check(encoder.contextControl(MCDR_ABI::D3D12InvalidateReconstructionInputs)) {
            "Reconstruction inputs remain active: ${MCDR_ABI.D3D12LastError()}"
        }
    }

}
