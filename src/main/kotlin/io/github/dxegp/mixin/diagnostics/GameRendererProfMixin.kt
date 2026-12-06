package io.github.dxegp.mixin.diagnostics

import io.github.dxegp.diagnostics.D3D12RenderProf
import net.minecraft.client.renderer.GameRenderer
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo

@Mixin(GameRenderer::class)
abstract class GameRendererProfMixin {
    @Inject(method = ["extract"], at = [At("HEAD")], remap = false)
    private fun D3D12ProfExtractHead(callback: CallbackInfo) {
        D3D12RenderProf.begin(D3D12RenderProf.EXTRACT)
    }

    @Inject(method = ["extract"], at = [At("RETURN")], remap = false)
    private fun D3D12ProfExtractReturn(callback: CallbackInfo) {
        D3D12RenderProf.end(D3D12RenderProf.EXTRACT)
    }

    @Inject(method = ["render"], at = [At("HEAD")], remap = false)
    private fun D3D12ProfRenderHead(callback: CallbackInfo) {
        D3D12RenderProf.begin(D3D12RenderProf.RENDER)
    }

    @Inject(method = ["render"], at = [At("RETURN")], remap = false)
    private fun D3D12ProfRenderReturn(callback: CallbackInfo) {
        D3D12RenderProf.end(D3D12RenderProf.RENDER)
    }

    @Inject(method = ["renderLevel"], at = [At("HEAD")], remap = false)
    private fun D3D12ProfRenderLevelHead(callback: CallbackInfo) {
        D3D12RenderProf.begin(D3D12RenderProf.WORLD)
    }

    @Inject(method = ["renderLevel"], at = [At("RETURN")], remap = false)
    private fun D3D12ProfRenderLevelReturn(callback: CallbackInfo) {
        D3D12RenderProf.end(D3D12RenderProf.WORLD)
    }
}
