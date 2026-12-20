package io.github.dxegp.mixin.diagnostics

import io.github.dxegp.diagnostics.D3D12RenderProf
import net.minecraft.client.Minecraft
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo

@Mixin(Minecraft::class)
abstract class MinecraftRenderFrameProfMixin {
    @Inject(method = ["renderFrame"], at = [At("HEAD")], remap = false)
    private fun D3D12ProfFrameHead(callback: CallbackInfo) {
        D3D12RenderProf.frameStart()
        D3D12RenderProf.begin(D3D12RenderProf.FRAME)
    }

    @Inject(method = ["renderFrame"], at = [At("RETURN")], remap = false)
    private fun D3D12ProfFrameReturn(callback: CallbackInfo) {
        D3D12RenderProf.end(D3D12RenderProf.FRAME)
        D3D12RenderProf.frameEnd()
    }
}
