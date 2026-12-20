package io.github.dxegp.mixin.client

import com.mojang.blaze3d.platform.InputConstants
import io.github.dxegp.diagnostics.D3D12DebugWindow
import net.minecraft.client.KeyboardHandler
import net.minecraft.client.Minecraft
import net.minecraft.client.input.KeyEvent
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo

@Mixin(KeyboardHandler::class)
abstract class DiagnosticsKeyboardMixin {
    @Inject(method = ["keyPress"], at = [At("HEAD")])
    private fun `dxr_mc$diagnosticsKey`(handle: Long, action: Int, event: KeyEvent, ci: CallbackInfo) {
        if (action == InputConstants.PRESS && handle != 0L && handle == Minecraft.getInstance().window.handle()) {
            D3D12DebugWindow.onInputPressed(InputConstants.getKey(event))
        }
    }
}
