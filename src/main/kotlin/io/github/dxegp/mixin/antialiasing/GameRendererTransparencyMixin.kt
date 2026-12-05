package io.github.dxegp.mixin.antialiasing

import io.github.dxegp.d3d12.device.isD3D12BackendActive
import net.minecraft.client.renderer.GameRenderer
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable

@Mixin(GameRenderer::class)
abstract class GameRendererTransparencyMixin {
    @Inject(method = ["useImprovedTransparency"], at = [At("HEAD")], cancellable = true)
    private fun `dxr_mc$forceD3D12Oit`(cir: CallbackInfoReturnable<Boolean>) {
        if (isD3D12BackendActive()) cir.returnValue = true
    }
}
