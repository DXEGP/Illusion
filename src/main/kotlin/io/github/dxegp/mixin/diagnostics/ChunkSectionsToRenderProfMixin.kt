package io.github.dxegp.mixin.diagnostics

import io.github.dxegp.diagnostics.D3D12RenderProf
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo

@Mixin(ChunkSectionsToRender::class)
abstract class ChunkSectionsToRenderProfMixin {
    @Inject(method = ["renderGroup"], at = [At("HEAD")], remap = false)
    private fun D3D12ProfRenderGroupHead(callback: CallbackInfo) {
        D3D12RenderProf.begin(D3D12RenderProf.RENDER_GROUP)
    }

    @Inject(method = ["renderGroup"], at = [At("RETURN")], remap = false)
    private fun D3D12ProfRenderGroupReturn(callback: CallbackInfo) {
        D3D12RenderProf.end(D3D12RenderProf.RENDER_GROUP)
    }
}
