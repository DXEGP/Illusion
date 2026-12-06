package io.github.dxegp.mixin.presentation

import com.llamalad7.mixinextras.injector.ModifyExpressionValue
import com.mojang.blaze3d.pipeline.RenderTarget
import io.github.dxegp.d3d12.device.isD3D12BackendActive
import io.github.dxegp.render.presentation.D3D12GUISplit
import net.minecraft.client.gui.render.GuiRenderer
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At

@Mixin(GuiRenderer::class)
abstract class GuiRendererTargetMixin {
    @ModifyExpressionValue(
        method = ["draw"],
        at = [At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/GameRenderer;" +
            "mainRenderTarget()Lcom/mojang/blaze3d/pipeline/RenderTarget;")],
        remap = false,
    )
    private fun `dxr_mc$GuiTargetInsteadOfMain`(original: RenderTarget): RenderTarget =
        if (isD3D12BackendActive()) D3D12GUISplit.targetForFrame() else original
}
