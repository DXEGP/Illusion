package io.github.dxegp.mixin.diagnostics

import io.github.dxegp.diagnostics.D3D12RenderProf
import com.mojang.blaze3d.framegraph.FrameGraphBuilder
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo

@Mixin(FrameGraphBuilder::class)
abstract class FrameGraphBuilderProfMixin {
    @Inject(method = ["execute(Lcom/mojang/blaze3d/resource/GraphicsResourceAllocator;" +
            "Lcom/mojang/blaze3d/framegraph/FrameGraphBuilder\$Inspector;)V"], at = [At("HEAD")], remap = false)
    private fun D3D12ProfExecFrameGraphHead(callback: CallbackInfo) {
        D3D12RenderProf.begin(D3D12RenderProf.EXECUTE_FRAMEGRAPH)
    }

    @Inject(method = ["execute(Lcom/mojang/blaze3d/resource/GraphicsResourceAllocator;" +
            "Lcom/mojang/blaze3d/framegraph/FrameGraphBuilder\$Inspector;)V"], at = [At("RETURN")], remap = false)
    private fun D3D12ProfExecFrameGraphReturn(callback: CallbackInfo) {
        D3D12RenderProf.end(D3D12RenderProf.EXECUTE_FRAMEGRAPH)
    }
}
