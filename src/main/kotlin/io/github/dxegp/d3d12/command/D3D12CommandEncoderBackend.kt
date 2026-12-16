package io.github.dxegp.d3d12.command

import com.mojang.renderpearl.backend.api.CommandEncoderBackend
import com.mojang.renderpearl.backend.api.RenderPassBackend
import com.mojang.renderpearl.api.buffers.GpuBuffer
import com.mojang.renderpearl.api.buffers.GpuBufferSlice
import com.mojang.renderpearl.api.commands.GpuFence
import com.mojang.renderpearl.api.buffers.TransientMemory
import com.mojang.renderpearl.api.commands.GpuQueryPool
import com.mojang.renderpearl.api.commands.RenderPass
import com.mojang.renderpearl.api.commands.RenderPassDescriptor
import com.mojang.renderpearl.api.textures.GpuTexture
import io.github.dxegp.diagnostics.IllusionLogger
import io.github.dxegp.diagnostics.RenderProfiling
import io.github.dxegp.diagnostics.D3D12RenderProf
import io.github.dxegp.diagnostics.D3D12DebugWindow
import io.github.dxegp.Illusion
import io.github.dxegp.d3d12.ffi.MCDR_ABI
import io.github.dxegp.d3d12.ffi.DisplayFrameSettlement
import io.github.dxegp.d3d12.ffi.CommandSubmissionOutcome
import io.github.dxegp.d3d12.ffi.CommandDestructionOutcome
import io.github.dxegp.d3d12.device.D3D12Device
import io.github.dxegp.d3d12.resource.*
import io.github.dxegp.d3d12.command.*
import io.github.dxegp.d3d12.surface.*
import org.joml.Vector4fc
import java.nio.ByteBuffer
import java.util.*
import java.util.function.Consumer
import kotlin.math.roundToLong

internal interface D3D12ReadbackCompletion : Runnable {
    fun cancel(failure: Throwable)

    companion object {
        fun cancellable(completion: Runnable, cancellation: Consumer<Throwable>): D3D12ReadbackCompletion =
            object : D3D12ReadbackCompletion {
                override fun run() = completion.run()
                override fun cancel(failure: Throwable) = cancellation.accept(failure)
            }

        fun cancellable(completion: Runnable, cancellationOwner: D3D12ReadbackCompletion): D3D12ReadbackCompletion =
            object : D3D12ReadbackCompletion {
                override fun run() = completion.run()
                override fun cancel(failure: Throwable) = cancellationOwner.cancel(failure)
            }

        fun owned(destination: GpuBuffer, completion: Runnable): D3D12ReadbackCompletion =
            object : D3D12ReadbackCompletion {
                private var terminal = false

                override fun run() {
                    if (terminal) return
                    terminal = true
                    completion.run()
                }

                override fun cancel(failure: Throwable) {
                    if (terminal) return
                    terminal = true
                    destination.close()
                    IllusionLogger.warnMessage("GPU readback was cancelled: ${failure.message}")
                }
            }
    }
}

/**
 * D3D12 [CommandEncoderBackend]。每个 native 上下文独立追踪三组 allocator 和对应的提交 fence。
 */
class D3D12CommandEncoderBackend internal constructor(
    private val device: D3D12Device?,
    private val recording: D3D12CommandRecording,
) : CommandEncoderBackend {
    private val commandLifetimeResources = mutableSetOf<AutoCloseable>()
    private var commandsDestroyed = false

    internal fun retainUntilCommandsClosed(resource: AutoCloseable) {
        check(!commandsDestroyed)
        commandLifetimeResources += resource
    }

    internal fun releaseCommandLifetimeResource(resource: AutoCloseable) {
        commandLifetimeResources.remove(resource)
    }

    internal fun destroyCommandsAndReleaseResources() {
        if (!commandsDestroyed) {
            settleCommandsForClosure()
            while (true) when (val settlement = settleDisplayPresentation(2_000L)) {
                DisplayFrameSettlement.Empty -> break
                is DisplayFrameSettlement.Completed -> Unit
                is DisplayFrameSettlement.TimedOut -> error(
                    "Device shutdown: display presentation remains pending serial=${settlement.receipt.serial}")
                is DisplayFrameSettlement.SubmissionUnknown -> error(
                    "Device shutdown: display submission remains unknown serial=${settlement.receipt.serial}")
            }
            if (!MCDR_ABI.D3D12WaitForFence(ctx,
                    MCDR_ABI.D3D12GetFenceValue(commandContext), 5_000_000_000L)) {
                IllusionLogger.warnMessage("Device shutdown: GPU fence timed out")
                error("Device shutdown: GPU commands remain active")
            }
            drainCompletedCallbacks()
            val destruction = MCDR_ABI.D3D12DestroyCommandEncoderCheckedV1(ctx)
            check(destruction == CommandDestructionOutcome.DESTROYED) {
                "Command context destruction did not complete: $destruction"
            }
            commandsDestroyed = true
        }
        this.transientMemory.close()
        while (commandLifetimeResources.isNotEmpty()) {
            val resource = commandLifetimeResources.first()
            resource.close()
            commandLifetimeResources.remove(resource)
        }
    }

    private val ctx: Long
    private val commandContext: MCDR_ABI.CommandContextHandle
    private val renderPassCommands: D3D12RenderPassCommands

    /** GUI 的防御性 `RSSetShadingRate` 复位要用同一条列表的上下文（只给同包调用方）。 */
    internal fun nativeCtx(): Long = nativeHandle()
    internal inline fun <T> recordCommands(crossinline action: (Long) -> T): T {
        ensureListOpen()
        return action(ctx)
    }

    internal fun commandDevice(): D3D12Device? = device
    internal fun settleDisplayPresentation(timeoutMs: Long): DisplayFrameSettlement {
        check(!commandsDestroyed) { "Command context is destroyed" }
        settleCommandWork()
        val sampling = D3D12DebugWindow.sampling
        val started = if (sampling) System.nanoTime() else 0L
        val result = MCDR_ABI.D3D12SettleDisplayFrameV1(ctx, timeoutMs)
        if (sampling && result != DisplayFrameSettlement.Empty) {
            D3D12DebugWindow.recordPresentWait(started, System.nanoTime())
        }
        return result
    }
    internal fun <T> contextControl(action: (Long) -> T): T {
        check(!commandsDestroyed) { "Command context is destroyed" }
        try { settleCommandWork() }
        catch (failure: Throwable) {
            if (recordingRejection !== failure) throw failure
        }
        check(!submissionFailed) { "Command submission result is unknown; resources remain retained" }
        if (recordingRejection == null) renderPassCommands.flush()
        return action(ctx)
    }
    internal fun abortDisplayFrame(): Boolean = contextControl { nativeContext ->
        val rejected = when (MCDR_ABI.D3D12CommandRecordingStatusV1(nativeContext)) {
            CommandSubmissionOutcome.RecordingRejected -> {
                if (recordingRejection == null)
                    recordingRejection = IllegalStateException("Command recording was rejected before submission")
                true
            }
            CommandSubmissionOutcome.Ready -> false
            CommandSubmissionOutcome.SubmissionUnknown -> {
                submissionFailed = true
                error("Command submission result is unknown; resources remain retained")
            }
            CommandSubmissionOutcome.OwnershipPending -> error("Command submission ownership remains pending")
            is CommandSubmissionOutcome.Submitted -> error("Recording status returned a submitted outcome")
        }
        if (rejected) {
            if (currentRenderPass != null) abortWorldRenderPassState()
            recording.discardRejectedDisplayFrame(nativeContext)
        }
        val aborted = MCDR_ABI.D3D12AbortDisplayFrame(nativeContext) == 1
        if (aborted && rejected) cancelPendingReadbacks()
        aborted
    }
    private val transientMemory: D3D12TransientMemory
    private val pendingCallbacks = mutableListOf<Runnable>()
    private val submittedCallbacks = ArrayDeque<Pair<Long, List<Runnable>>>()
    private var currentRenderPass: D3D12RenderPassBackend? = null
    private var declaredRenderPassToken = 0L
    /**
     * 本帧提交已交给渲染线程、尚未结算。改由 [ensureListOpen] 结算 —— 中间隔着 MC 的 extract，
     * 渲染线程早已提交，主线程基本不阻塞。
     */
    private var pendingSubmit = false
    private var pendingFenceBefore = 0L
    private var submissionFailed = false
    private var recordingRejection: IllegalStateException? = null
    private var recordingDiscarded = false
    private var closing = false

    init {
        this.ctx = try {
            MCDR_ABI.D3D12CreateCommandEncoder().also {
                check(it != 0L) { "dx12CreateCommandEncoder returned a null handle" }
            }
        } catch (failure: Throwable) {
            try { recording.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            throw failure
        }
        commandContext = MCDR_ABI.CommandContextHandle(ctx)
        renderPassCommands = D3D12RenderPassCommands(commandContext)
        try {
            this.transientMemory = D3D12TransientMemory(
                this.ctx, Runnable { this.openCommandList() }, Runnable { renderPassCommands.flush() },
            )
            retainUntilCommandsClosed(recording)
            retainUntilCommandsClosed(renderPassCommands)
            MCDR_ABI.D3D12BeginCommandList(this.ctx)
            check(MCDR_ABI.D3D12IsListOpen(commandContext)) { "Initial command list could not be opened" }
        } catch (failure: Throwable) {
            try {
                check(MCDR_ABI.D3D12DestroyCommandEncoderCheckedV1(this.ctx) == CommandDestructionOutcome.DESTROYED) {
                    "Initial command context destruction did not complete"
                }
                recording.close()
            } catch (cleanup: Throwable) {
                failure.addSuppressed(cleanup)
            }
            throw failure
        }
    }

    /** Native CommandContext* handle (used by surface blit + render pass). */
    fun nativeHandle(): Long {
        ensureListOpen()
        return this.ctx
    }

    private fun ensureListOpen() {
        openCommandList()
        renderPassCommands.flush()
    }

    private fun openCommandList() {
        check(!commandsDestroyed && !closing) { "Command encoder is closed" }
        recordingRejection?.let { throw it }
        settleCommandWork()
        check(!submissionFailed) { "Command submission failed; context remains retained" }
        drainCompletedCallbacks()
        if (!MCDR_ABI.D3D12IsListOpen(commandContext)) {
            MCDR_ABI.D3D12BeginCommandList(this.ctx)
            check(MCDR_ABI.D3D12IsListOpen(commandContext)) { "Command list could not be opened" }
        }
    }

    private var lastSubmittedFence = 0L

    private fun settleCommandWork() {
        settlePendingSubmit()
        if (recordingRejection == null && !submissionFailed) {
            recording.retireSubmittedDisplayFrame(ctx, lastSubmittedFence)
        }
    }

    /**
     * 结算上一帧挂起的异步提交。必须在下一帧 dx12BeginCommandList **之前**：begin 会读写 ctx 的
     * fenceValue / currentListSlot / commandList / resourceState，未结算就 Reset 会产生数据竞争。
     */
    private fun settlePendingSubmit() {
        if (!this.pendingSubmit) return
        val prof = RenderProfiling.enabled
        val sampling = D3D12DebugWindow.sampling
        val t0 = if (prof || sampling) System.nanoTime() else 0L
        val outcome = MCDR_ABI.D3D12SettleCommandSubmissionV1(this.ctx, 10_000L)
        if (prof || sampling) {
            val completed = System.nanoTime()
            if (prof) gProfWaitSubmitNs += completed - t0
            if (sampling) D3D12DebugWindow.recordCommandWait(t0, completed)
        }
        when (outcome) {
            is CommandSubmissionOutcome.Submitted -> {
                check(outcome.fence == Math.incrementExact(pendingFenceBefore)) { "Unexpected asynchronous submission fence" }
                this.pendingSubmit = false
                acceptSubmission(outcome.fence)
            }
            CommandSubmissionOutcome.RecordingRejected -> {
                this.pendingSubmit = false
                val failure = recordingRejection ?: IllegalStateException("Command recording was rejected before submission")
                    .also { recordingRejection = it }
                throw failure
            }
            CommandSubmissionOutcome.OwnershipPending -> error("Async submission ownership remains pending")
            CommandSubmissionOutcome.SubmissionUnknown -> {
                submissionFailed = true
                error("Async command submission result is unknown; resources remain retained")
            }
            CommandSubmissionOutcome.Ready -> error("Async command submission returned an invalid ready outcome")
        }
    }

    private fun discardRejectedRecording() {
        when (MCDR_ABI.D3D12CommandRecordingStatusV1(ctx)) {
            CommandSubmissionOutcome.RecordingRejected -> {
                check(abortDisplayFrame()) {
                    "Could not discard rejected recording: ${MCDR_ABI.D3D12LastError()}"
                }
            }
            CommandSubmissionOutcome.SubmissionUnknown -> error("Command submission result is unknown; resources remain retained")
            CommandSubmissionOutcome.OwnershipPending -> error("Command submission ownership remains pending")
            CommandSubmissionOutcome.Ready -> Unit
            is CommandSubmissionOutcome.Submitted -> error("Recording status returned a submitted outcome")
        }
    }

    private fun settleCommandsForClosure() {
        try { settleCommandWork() }
        catch (failure: Throwable) {
            if (recordingRejection !== failure) throw failure
        }
        check(!submissionFailed) { "Failed submission retains its command resources" }
        discardRejectedRecording()
        if (pendingCallbacks.isNotEmpty()) {
            try {
                submit()
                settleCommandWork()
            } catch (failure: Throwable) {
                if (recordingRejection !== failure) throw failure
                discardRejectedRecording()
            }
        }
    }

    private fun cancelPendingReadbacks() {
        val failure = recordingRejection ?: IllegalStateException("Command recording was rejected before submission")
            .also { recordingRejection = it }
        recordingDiscarded = true
        val callbacks = pendingCallbacks.toList()
        pendingCallbacks.clear()
        for (callback in callbacks) {
            if (callback is D3D12ReadbackCompletion) {
                try { callback.cancel(failure) }
                catch (cleanup: Throwable) {
                    failure.addSuppressed(cleanup)
                    IllusionLogger.warnMessage("GPU readback cancellation failed: $cleanup")
                }
            } else {
                IllusionLogger.warnMessage("Unsubmitted GPU readback was cancelled; its callback has no owner cancellation contract: $callback")
            }
        }
    }

    private fun acceptSubmission(submittedFence: Long) {
        lastSubmittedFence = submittedFence
        if (pendingCallbacks.isNotEmpty()) {
            submittedCallbacks.addLast(submittedFence to pendingCallbacks.toList())
            pendingCallbacks.clear()
        }
        this.transientMemory.rotate(submittedFence)
        drainCompletedCallbacks()
    }

    private fun drainCompletedCallbacks() {
        while (submittedCallbacks.isNotEmpty()) {
            val submission = submittedCallbacks.first()
            if (!transientMemory.awaitFence(submission.first, 0L)) return
            submittedCallbacks.removeFirst()
            for (callback in submission.second) {
                try {
                    callback.run()
                } catch (failure: Throwable) {
                    IllusionLogger.warnMessage("GPU completion callback failed: $failure")
                    failure.printStackTrace()
                }
            }
        }
    }

    private fun textureHandle(texture: GpuTexture): Long = (texture as D3D12GpuTexture).handle()

    private fun bufferHandle(buffer: GpuBuffer): Long = (buffer as D3D12GpuBuffer).handle()

    private fun profMs(ns: Double): Double {
        return (ns * 1e-6 * 100.0).roundToLong() / 100.0
    }

    override fun transientMemory(): TransientMemory {
        return this.transientMemory
    }

    private val passColors = MCDR_ABI.RenderPassColors()

    override fun createRenderPass(descriptor: RenderPassDescriptor): RenderPassBackend {
        check(currentRenderPass == null) { "A render pass is already open" }
        val colorAttachments: List<RenderPassDescriptor.Attachment<Optional<Vector4fc>>?> =
            descriptor.colorAttachments()
        val colorCount = colorAttachments.size
        require(colorCount <= MCDR_ABI.RenderPassColors.MAX_TARGETS) { "Too many render targets: $colorCount" }
        ensureListOpen()
        for (i in 0 until colorCount) {
            val attachment = colorAttachments[i]
            if (attachment == null) {
                passColors.bind(i, 0L, 0)
                continue
            }
            val view = attachment.textureView()
            val mip = if (view is D3D12GpuTextureView) view.baseMip() else 0
            passColors.bind(i, textureHandle(view.texture()), mip)
            val color = attachment.clearValue().orElse(null) ?: continue
            passColors.clear(i, color.x(), color.y(), color.z(), color.w())
        }

        var depthTexture = 0L
        var depthMip = 0
        var depthClearFlag: Byte = 0
        var depthClearValue = 0.0
        val depthAttachment = descriptor.depthAttachment()
        if (depthAttachment != null) {
            val depthView = depthAttachment.textureView()
            depthTexture = (depthView.texture() as D3D12GpuTexture).handle()
            if (depthView is D3D12GpuTextureView) {
                depthMip = depthView.baseMip()
            }
            if (depthAttachment.clearValue().isPresent) {
                depthClearFlag = 1
                depthClearValue = depthAttachment.clearValue().asDouble
            }
        }

        val area = descriptor.renderArea
        try {
            MCDR_ABI.D3D12BeginRenderPass(commandContext, passColors, colorCount, depthTexture, depthMip,
                depthClearFlag, depthClearValue, area.x(), area.y(), area.width(), area.height())
            declaredRenderPassToken = recording.beginRasterPass(this.ctx)
        } catch (failure: Throwable) {
            abortRasterPass(declaredRenderPassToken, failure)
            declaredRenderPassToken = 0L
            throw failure
        }
        val pass = try {
            recording.createRenderPass(this.device, this.ctx, descriptor, this.transientMemory, renderPassCommands)
        } catch (failure: Throwable) {
            val token = declaredRenderPassToken
            abortRasterPass(token, failure)
            declaredRenderPassToken = 0L
            throw failure
        }
        this.currentRenderPass = pass
        return pass
    }

    /**
     * 把 `src` 画到 `dst`（整屏三角形 + 线性采样，允许两边尺寸不同），目标留在 RENDER_TARGET 供随后的 pass
     * 直接用（renderScale != 100 时主渲染目标是缩放尺寸，1:1 copy 搬不过去）。返回 false = 没搬成，调用方回退。
     */
    fun recordTextureBlit(src: D3D12GpuTexture, dst: D3D12GpuTexture): Boolean {
        this.ensureListOpen()
        return MCDR_ABI.dx12BlitTextureToTexture(this.ctx, src.handle(), dst.handle())
    }
    override fun submitRenderPass() {
        if (currentRenderPass == null) return
        val token = declaredRenderPassToken
        try {
            renderPassCommands.finish(token)
        } catch (failure: Throwable) {
            abortRasterPass(token, failure)
            throw failure
        } finally {
            declaredRenderPassToken = 0L
            this.currentRenderPass = null
        }
    }

    private fun abortRasterPass(token: Long, failure: Throwable) {
        renderPassCommands.discard()
        try { MCDR_ABI.D3D12EndRenderPass(this.ctx) }
        catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
        resetFailedRasterPass(token, failure)
    }

    private fun resetFailedRasterPass(token: Long, failure: Throwable) {
        try { recording.failRasterPass(this.ctx, token) }
        catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
    }

    internal fun abortWorldRenderPassState() {
        val hadRenderPass = currentRenderPass != null
        declaredRenderPassToken = 0L
        if (!hadRenderPass) return
        try {
            renderPassCommands.discard()
            MCDR_ABI.D3D12EndRenderPass(this.ctx)
        } finally {
            currentRenderPass = null
        }
    }

    override fun clearColorTexture(colorTexture: GpuTexture, clearColor: Vector4fc) {
        this.ensureListOpen()
        MCDR_ABI.D3D12ClearColorTexture(this.ctx, textureHandle(colorTexture),
            clearColor.x(), clearColor.y(), clearColor.z(), clearColor.w())
    }

    override fun clearColorAndDepthTextures(colorTexture: GpuTexture, clearColor: Vector4fc,
        depthTexture: GpuTexture, clearDepth: Double) {
        this.ensureListOpen()
        MCDR_ABI.D3D12ClearColorTexture(this.ctx, textureHandle(colorTexture),
            clearColor.x(), clearColor.y(), clearColor.z(), clearColor.w())
        MCDR_ABI.D3D12ClearDepthTexture(this.ctx, textureHandle(depthTexture), clearDepth)
    }

    override fun clearColorAndDepthTextures(colorTexture: GpuTexture, clearColor: Vector4fc,
        depthTexture: GpuTexture, clearDepth: Double, regionX: Int, regionY: Int,
        regionWidth: Int, regionHeight: Int, mipLevel: Int) {
        this.ensureListOpen()
        MCDR_ABI.D3D12ClearColorTextureRegion(this.ctx, textureHandle(colorTexture),
            clearColor.x(), clearColor.y(), clearColor.z(), clearColor.w(),
            regionX, regionY, regionWidth, regionHeight)
        MCDR_ABI.D3D12ClearDepthTextureRegion(this.ctx, textureHandle(depthTexture),
            clearDepth, regionX, regionY, regionWidth, regionHeight)
    }

    override fun clearDepthTexture(depthTexture: GpuTexture, clearDepth: Double) {
        this.ensureListOpen()
        MCDR_ABI.D3D12ClearDepthTexture(this.ctx, textureHandle(depthTexture), clearDepth)
    }

    /** 清模板纹理（26.3 已从接口移除，保留实现）。native 返回 1=成功 / 0=失败，不检查。 */
    override fun clearStencilTexture(texture: GpuTexture, value: Int) {
        this.ensureListOpen()
        MCDR_ABI.D3D12ClearStencilTexture(this.ctx, textureHandle(texture), value)
    }

    override fun writeToBuffer(destination: GpuBufferSlice, data: ByteBuffer) {
        if (this.transientMemory.stageTerrainCopy(destination, data)) return
        var prepared: D3D12PreparedBufferUpload? = null
        try {
            prepared = recording.prepareBufferUpload(destination, data)
            val payload = prepared?.payload ?: data
            this.ensureListOpen()
            val staging = this.transientMemory.uploadStaging(payload, 1L, GpuBuffer.USAGE_COPY_SRC)
            this.transientMemory.recordBufferCopy(staging, destination, payload.remaining().toLong(), payload)
            prepared?.confirmRecorded()
        } catch (failure: Throwable) {
            try { prepared?.discard() }
            catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            throw failure
        }
    }

    override fun copyToBuffer(source: GpuBufferSlice, target: GpuBufferSlice) {
        if (!this.transientMemory.terrainCopiesActive) this.ensureListOpen()
        this.transientMemory.recordBufferCopy(source, target, source.length())
    }

    override fun writeToTexture(destination: GpuTexture, source: ByteBuffer, mipLevel: Int,
        depthOrLayer: Int, destX: Int, destY: Int, width: Int, height: Int) {
        this.ensureListOpen()
        val staging = this.transientMemory.uploadStaging(source, 1L, GpuBuffer.USAGE_COPY_SRC)
        MCDR_ABI.D3D12WriteToTexture(this.ctx, bufferHandle(staging.buffer()), staging.offset(),
            width, height, textureHandle(destination), mipLevel, depthOrLayer, destX, destY)
    }

    override fun copyBufferToTexture(source: GpuBufferSlice, sourceX: Int, sourceY: Int,
        sourceWidth: Int, sourceHeight: Int, destination: GpuTexture, destinationX: Int,
        destinationY: Int, copyWidth: Int, copyHeight: Int, mipLevel: Int, arrayLayer: Int) {
        this.ensureListOpen()
        val texelSize = destination.format.blockSize()
        val skipTexels = sourceX.toLong() + sourceY.toLong() * sourceWidth
        val skipBytes = skipTexels * texelSize.toLong()
        MCDR_ABI.D3D12CopyBufferToTexture(this.ctx, bufferHandle(source.buffer()),
            source.offset() + skipBytes, sourceWidth, sourceHeight,
            textureHandle(destination), mipLevel, arrayLayer,
            destinationX, destinationY, copyWidth, copyHeight)
    }

    override fun copyTextureToBuffer(source: GpuTexture, destination: GpuBuffer, offset: Long,
        callback: Runnable, mipLevel: Int) {
        this.copyTextureToBuffer(source, destination, offset, callback, mipLevel,
            0, 0, source.getWidth(mipLevel), source.getHeight(mipLevel))
    }

    override fun copyTextureToBuffer(source: GpuTexture, destination: GpuBuffer, offset: Long,
        callback: Runnable, mipLevel: Int, x: Int, y: Int, width: Int, height: Int) {
        try {
            this.ensureListOpen()
        } catch (failure: Throwable) {
            if (callback is D3D12ReadbackCompletion) {
                if (recordingDiscarded) {
                    try { callback.cancel(failure) }
                    catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
                }
                else if (recordingRejection != null) pendingCallbacks.add(callback)
            }
            throw failure
        }
        MCDR_ABI.D3D12CopyTextureToBuffer(this.ctx, textureHandle(source), mipLevel, 0,
            x, y, width, height, bufferHandle(destination), offset)
        (destination as D3D12GpuBuffer).recordWrite()
        this.pendingCallbacks.add(callback)
        if (this.device == null) {
            this.submit()
            check(MCDR_ABI.D3D12WaitForFence(ctx, MCDR_ABI.D3D12GetFenceValue(commandContext), 5_000_000_000L)) {
                "Readback submission remains active"
            }
            drainCompletedCallbacks()
        }
    }

    override fun copyTextureToTexture(source: GpuTexture, destination: GpuTexture, mipLevel: Int,
        destX: Int, destY: Int, sourceX: Int, sourceY: Int, width: Int, height: Int) {
        this.ensureListOpen()
        MCDR_ABI.D3D12CopyTextureToTexture(this.ctx, textureHandle(source),
            textureHandle(destination), mipLevel, 0, sourceX, sourceY, destX, destY, width, height)
    }

    override fun createFence(): GpuFence {
        this.ensureListOpen()
        return contextFence(Math.incrementExact(MCDR_ABI.D3D12GetFenceValue(commandContext)))
    }

    // DynamicGpuData.reset rotates after submit. No further command can use that slot until we regain ownership.
    internal fun pendingRingFence(): GpuFence? {
        if (!pendingSubmit) return null
        check(!commandsDestroyed && !closing && !submissionFailed)
        return contextFence(Math.incrementExact(pendingFenceBefore), Thread.currentThread())
    }

    private fun contextFence(target: Long, ringOwner: Thread? = null): GpuFence = object : GpuFence {
        private var completed = false

        override fun awaitCompletion(timeoutNS: Long): Boolean {
            if (completed) return true
            check(!commandsDestroyed) { "Fence belongs to a destroyed command context" }
            if (ringOwner != null && timeoutNS == GpuFence.NO_TIMEOUT) {
                check(ringOwner === Thread.currentThread()) { "Ring buffer changed recording threads" }
                if (pendingSubmit) settlePendingSubmit()
                check(target <= lastSubmittedFence) { "Ring buffer submission was rejected" }
            }
            completed = transientMemory.awaitFence(target, timeoutNS)
            // MappableRingBuffer ignores the return value of an infinite wait and would overwrite a live slot.
            check(ringOwner == null || completed || timeoutNS != GpuFence.NO_TIMEOUT) { "GPU fence $target did not complete" }
            return completed
        }

        override fun close() { completed = true }
    }

    override fun writeTimestamp(pool: GpuQueryPool, index: Int) {
        this.ensureListOpen()
        MCDR_ABI.D3D12WriteTimestamp(this.ctx, (pool as D3D12GpuQueryPool).nativeHandle(), index)
    }

    override fun submit() {
        check(!commandsDestroyed && !closing) { "Command encoder is closed" }
        if (currentRenderPass != null) submitRenderPass()
        openCommandList()

        val fenceBefore = MCDR_ABI.D3D12GetFenceValue(commandContext)

        val asyncStarted = this.device != null && MCDR_ABI.D3D12AsyncRenderBeginFrame(this.ctx)
        if (!asyncStarted) {
            submissionFailed = true
            when (val outcome = MCDR_ABI.D3D12SubmitV1(this.ctx)) {
                is CommandSubmissionOutcome.Submitted -> {
                    check(outcome.fence > fenceBefore) { "Command submission failed to publish its fence" }
                    submissionFailed = false
                    acceptSubmission(outcome.fence)
                }
                CommandSubmissionOutcome.RecordingRejected -> {
                    submissionFailed = false
                    val failure = IllegalStateException("Command recording was rejected before submission")
                    recordingRejection = failure
                    throw failure
                }
                CommandSubmissionOutcome.OwnershipPending -> error("Command submission ownership remains pending")
                CommandSubmissionOutcome.SubmissionUnknown -> error("Command submission result is unknown; resources remain retained")
                CommandSubmissionOutcome.Ready -> error("Command submission returned no recorded work")
            }
            return
        }

        this.pendingFenceBefore = fenceBefore
        this.pendingSubmit = true

        val prof = RenderProfiling.enabled
        val profStart = System.nanoTime()
        if (prof) {
            if (gProfLastSubmitNs != 0L) gProfIntervalNs += profStart - gProfLastSubmitNs
            gProfLastSubmitNs = profStart
        }

        MCDR_ABI.D3D12AsyncSendCommandsReady(this.ctx)

        if (prof) {
            ++gProfAsyncFrames
            gProfTotalNs += System.nanoTime() - profStart
            if (gProfAsyncFrames % PROF_INTERVAL == 0L) {
                val inv = 1.0 / PROF_INTERVAL
                IllusionLogger.debugMessage("prof n=${PROF_INTERVAL}"
                    + " frameInterval=${profMs(gProfIntervalNs * inv)}"
                    + "ms waitSubmit=${profMs(gProfWaitSubmitNs * inv)}"
                    + "ms submitTotal=${profMs(gProfTotalNs * inv)}ms")
                D3D12RenderProf.logRasterDrawTiming(PROF_INTERVAL)
                System.err.flush()
                gProfIntervalNs = 0L
                gProfWaitSubmitNs = 0L; gProfTotalNs = 0L
            }
        }
    }
    fun close() {
        if (commandsDestroyed) {
            destroyCommandsAndReleaseResources()
            return
        }
        settleCommandsForClosure()
        if (this.device == null) this.closing = true
        if (this.currentRenderPass != null) submitRenderPass()
        MCDR_ABI.D3D12EndCommandList(this.ctx)
        if (this.device == null) {
            destroyCommandsAndReleaseResources()
        } else {
            drainCompletedCallbacks()
        }
    }

    companion object {
        private const val PROF_INTERVAL = 300
        private var gProfAsyncFrames = 0L
        private var gProfLastSubmitNs = 0L
        private var gProfIntervalNs = 0L
        private var gProfWaitSubmitNs = 0L
        private var gProfTotalNs = 0L
    }
}

