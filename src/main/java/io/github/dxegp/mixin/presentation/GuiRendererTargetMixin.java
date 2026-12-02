package io.github.dxegp.mixin.presentation;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.mojang.blaze3d.pipeline.RenderTarget;
import io.github.dxegp.d3d12.device.D3D12ActiveBackendKt;
import io.github.dxegp.render.presentation.D3D12GUISplit;
import net.minecraft.client.gui.render.GuiRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * 把界面的渲染目标从「与世界共用的主渲染目标」换成 GUI 自己的窗口尺寸目标。`draw()` 只在开头取一次
 * `mainRenderTarget()`，后面两个 draw range、清深度、模糊都用这个局部变量，所以一处 `@ModifyExpressionValue`
 * 就覆盖整段界面绘制。未启用时返回原值。
 */
@Mixin(GuiRenderer.class)
public class GuiRendererTargetMixin {
    @ModifyExpressionValue(method = "draw", at = @At(value = "INVOKE",
                     target = "Lnet/minecraft/client/renderer/GameRenderer;" +
                             "mainRenderTarget()Lcom/mojang/blaze3d/pipeline/RenderTarget;"),
            remap = false)
    private RenderTarget dxr_mc$GuiTargetInsteadOfMain(RenderTarget original) {
        return D3D12ActiveBackendKt.isD3D12BackendActive() ? D3D12GUISplit.targetForFrame() : original;
    }
}
