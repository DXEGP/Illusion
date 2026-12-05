package io.github.dxegp.render.reconstruction

import com.mojang.renderpearl.api.textures.GpuTexture
import io.github.dxegp.d3d12.command.D3D12CommandEncoderBackend
import io.github.dxegp.d3d12.resource.D3D12GpuTexture
import io.github.dxegp.render.frame.vanilla.VanillaFrameInputs
import io.github.dxegp.render.frame.vanilla.VanillaFrameCoordinator
import io.github.dxegp.render.frame.vanilla.VanillaFrameInputResources
import net.minecraft.client.Minecraft

internal object ReconstructionFrameInputs : AutoCloseable {
    private data class Capture(val frame: VanillaFrameInputs, val depth: D3D12GpuTexture)

    private var owner: D3D12CommandEncoderBackend? = null
    private var depth: D3D12GpuTexture? = null
    private var snapshot: Capture? = null

    private fun retainCommandOwner(encoder: D3D12CommandEncoderBackend) {
        check(owner == null || owner === encoder) { "Reconstruction inputs changed command owner" }
        if (owner == null) {
            encoder.retainUntilCommandsClosed(this)
            owner = encoder
        }
    }

    fun capture(encoder: D3D12CommandEncoderBackend, minecraft: Minecraft) {
        io.github.dxegp.render.vrs.D3D12ShadingRateImage.captureWorldDepth(encoder)
        if (capturedDepth() != null) return
        snapshot = null
        val frame = VanillaFrameCoordinator.currentFrame() ?: return
        retainCommandOwner(encoder)
        val source = minecraft.gameRenderer.mainRenderTarget().depthTexture as? D3D12GpuTexture ?: return
        if (source.isClosed()) return
        val width = source.getWidth(0)
        val height = source.getHeight(0)
        if (width != frame.identity.width || height != frame.identity.height) return
        val existing = depth
        val target = if (existing != null && !existing.isClosed() && existing.format == source.format &&
            existing.getWidth(0) == width && existing.getHeight(0) == height
        ) {
            existing
        } else {
            val created = D3D12GpuTexture(
                GpuTexture.USAGE_COPY_SRC or GpuTexture.USAGE_COPY_DST or GpuTexture.USAGE_TEXTURE_BINDING,
                "Reconstruction world depth", source.format, width, height, 1, 1,
            )
            depth = created
            existing?.close()
            created
        }
        val identity = frame.identity
        encoder.recordCommands { ctx ->
            VanillaFrameCoordinator.declaredPass(ctx, VanillaFrameInputResources.DEPTH_CAPTURE_PASS,
                VanillaFrameInputResources.textureCopy(source.handle(), target.handle(), identity.resourceVersion),
                graphicsEffects = 0) {
                encoder.copyTextureToTexture(source, target, 0, 0, 0, 0, 0, width, height)
            }
        }
        snapshot = Capture(frame, target)
    }

    fun capturedDepth(): D3D12GpuTexture? = snapshot?.takeIf {
        it.frame === VanillaFrameCoordinator.currentFrame() && !it.depth.isClosed()
    }?.depth

    fun invalidate() {
        snapshot = null
    }

    override fun close() {
        invalidate()
        val resource = depth
        depth = null
        owner = null
        resource?.close()
    }
}
