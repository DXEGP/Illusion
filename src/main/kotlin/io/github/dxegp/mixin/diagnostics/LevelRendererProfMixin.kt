package io.github.dxegp.mixin.diagnostics

import io.github.dxegp.diagnostics.D3D12RenderProf
import net.minecraft.client.renderer.LevelRenderer
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable

@Mixin(LevelRenderer::class)
abstract class LevelRendererProfMixin {
    @Inject(method = ["submitFeatures"], at = [At("HEAD")], remap = false)
    private fun D3D12ProfSubmitFeaturesHead(callback: CallbackInfo) {
        D3D12RenderProf.begin(D3D12RenderProf.SUBMIT_FEATURES)
    }

    @Inject(method = ["submitFeatures"], at = [At("RETURN")], remap = false)
    private fun D3D12ProfSubmitFeaturesReturn(callback: CallbackInfo) {
        D3D12RenderProf.end(D3D12RenderProf.SUBMIT_FEATURES)
    }

    @Inject(method = ["prepareChunkRenders"], at = [At("HEAD")], remap = false)
    private fun D3D12ProfPrepareChunksHead(callback: CallbackInfoReturnable<ChunkSectionsToRender>) {
        D3D12RenderProf.begin(D3D12RenderProf.PREPARE_CHUNKS)
    }

    @Inject(method = ["prepareChunkRenders"], at = [At("RETURN")], remap = false)
    private fun D3D12ProfPrepareChunksReturn(callback: CallbackInfoReturnable<ChunkSectionsToRender>) {
        D3D12RenderProf.end(D3D12RenderProf.PREPARE_CHUNKS)
    }

    @Inject(method = ["compileSections"], at = [At("HEAD")], remap = false)
    private fun D3D12ProfCompileSectionsHead(callback: CallbackInfo) {
        D3D12RenderProf.begin(D3D12RenderProf.COMPILE_SECTIONS)
    }

    @Inject(method = ["compileSections"], at = [At("RETURN")], remap = false)
    private fun D3D12ProfCompileSectionsReturn(callback: CallbackInfo) {
        D3D12RenderProf.end(D3D12RenderProf.COMPILE_SECTIONS)
    }
}
