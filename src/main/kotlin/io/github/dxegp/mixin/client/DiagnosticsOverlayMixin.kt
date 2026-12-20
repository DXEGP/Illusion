package io.github.dxegp.mixin.client

import com.llamalad7.mixinextras.injector.wrapoperation.Operation
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation
import com.mojang.blaze3d.platform.Window
import io.github.dxegp.d3d12.device.isD3D12BackendActive
import io.github.dxegp.diagnostics.D3D12DebugWindow
import io.github.dxegp.render.compilation.VanillaPipelineCompiler
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.Gui
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.network.chat.Component
import org.spongepowered.asm.mixin.Final
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.Shadow
import org.spongepowered.asm.mixin.injection.At

@Mixin(Gui::class)
abstract class DiagnosticsOverlayMixin {
    @Shadow @Final private lateinit var minecraft: Minecraft

    @WrapOperation(method = ["extractRenderState"], at = [At(value = "INVOKE",
        target = "Lnet/minecraft/client/gui/GuiGraphicsExtractor;applyCursor(Lcom/mojang/blaze3d/platform/Window;)V")])
    private fun D3D12ExtractDiagnostics(graphics: GuiGraphicsExtractor, window: Window, original: Operation<Void?>) {
        original.call(graphics, window)
        D3D12DebugWindow.extractRenderState(minecraft, graphics)
        if (!isD3D12BackendActive()) return
        val [completed, total] = VanillaPipelineCompiler.warmupProgress() ?: return
        if (total <= 0 || completed >= total) return

        val font = minecraft.font
        val label = Component.translatableWithFallback("dxr_mc.shader_warmup", "Compiling shaders %s/%s", completed, total)
        val margin = 6
        val padding = 5
        val textX = margin + padding
        val textY = margin + padding
        val barY = textY + font.lineHeight + 3
        val barWidth = maxOf(104, font.width(label))
        val barHeight = 3
        val filled = (barWidth.toLong() * completed.coerceAtLeast(0) / total).toInt()

        graphics.nextStratum()
        graphics.fill(margin, margin, textX + barWidth + padding, barY + barHeight + padding, 0xD0141820.toInt())
        graphics.text(font, label, textX, textY, -1, false)
        graphics.fill(textX, barY, textX + barWidth, barY + barHeight, 0xFF3A4654.toInt())
        if (filled > 0) graphics.fill(textX, barY, textX + filled, barY + barHeight, 0xFF75C8F4.toInt())
    }
}
