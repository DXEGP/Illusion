package io.github.dxegp.mixin.antialiasing;

import io.github.dxegp.d3d12.device.D3D12ActiveBackendKt;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(GameRenderer.class)
public abstract class GameRendererTransparencyMixin {

    @Inject(method = "useImprovedTransparency", at = @At("HEAD"), cancellable = true)
    private void dxr_mc$forceD3D12Oit(CallbackInfoReturnable<Boolean> cir) {
        if (D3D12ActiveBackendKt.isD3D12BackendActive()) {
            cir.setReturnValue(Boolean.TRUE);
        }
    }
}
