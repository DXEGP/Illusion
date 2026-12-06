package io.github.dxegp.mixin.presentation

import com.llamalad7.mixinextras.injector.ModifyExpressionValue
import com.mojang.blaze3d.pipeline.RenderTarget
import io.github.dxegp.d3d12.device.isD3D12BackendActive
import io.github.dxegp.render.presentation.D3D12GUISplit
import net.minecraft.client.renderer.GameRenderer
import org.objectweb.asm.Opcodes
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo

@Mixin(GameRenderer::class)
abstract class GameRendererBlurTargetMixin {
    @Inject(method = ["processBlurEffect"], at = [At("HEAD")], remap = false)
    private fun illusionPrepareBlurBackdrop(callback: CallbackInfo) {
        if (isD3D12BackendActive()) D3D12GUISplit.prepareBlurBackdrop()
    }

    @ModifyExpressionValue(
        method = ["processBlurEffect"],
        at = [At(value = "FIELD", target = "Lnet/minecraft/client/renderer/GameRenderer;" +
            "mainRenderTarget:Lcom/mojang/blaze3d/pipeline/RenderTarget;", opcode = Opcodes.GETFIELD)],
        remap = false,
    )
    private fun `dxr_mc$guiTargetForBlur`(original: RenderTarget): RenderTarget =
        if (isD3D12BackendActive()) D3D12GUISplit.targetForFrame() else original
}
