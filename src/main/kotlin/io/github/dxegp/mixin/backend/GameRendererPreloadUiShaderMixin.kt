package io.github.dxegp.mixin.backend

import com.llamalad7.mixinextras.injector.wrapoperation.Operation
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation
import com.mojang.blaze3d.pipeline.PipelineCache
import com.mojang.jtracy.TracyClient
import io.github.dxegp.d3d12.device.D3D12Device
import io.github.dxegp.d3d12.shader.D3D12FallbackShaderSource
import net.minecraft.client.renderer.GameRenderer
import net.minecraft.client.renderer.RenderPipelines
import net.minecraft.server.packs.resources.ResourceManager
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo

@Mixin(GameRenderer::class)
abstract class GameRendererPreloadUiShaderMixin {
    private companion object {
        @JvmStatic
        @Inject(method = ["preloadUiShader"], at = [At("HEAD")])
        private fun `dxr_mc$captureVanillaShaderProvider`(resourceManager: ResourceManager, callback: CallbackInfo) {
            D3D12FallbackShaderSource.setProvider(resourceManager)
        }

        @JvmStatic
        @WrapOperation(
            method = ["preloadUiShader"],
            at = [At(value = "INVOKE", target = "Lcom/mojang/blaze3d/systems/RenderSystem;" +
                "setFallbackPipelineCache(Lcom/mojang/blaze3d/pipeline/PipelineCache;)V")],
        )
        private fun `dxr_mc$prewarmUiPipelines`(cache: PipelineCache, original: Operation<Unit>) {
            val frontend = cache as PipelineCacheReloadAccessor
            val device = (frontend.illusionDevice() as? FrontendGpuDeviceBackendAccessor)?.illusionBackend()
            if (device is D3D12Device) {
                val pipelines = if (TracyClient.isAvailable()) {
                    listOf(RenderPipelines.GUI, RenderPipelines.GUI_TEXTURED, RenderPipelines.TRACY_BLIT)
                } else {
                    listOf(RenderPipelines.GUI, RenderPipelines.GUI_TEXTURED)
                }
                device.pipelines.prewarmPipelines(frontend.illusionShaderSource(), pipelines)
            }
            original.call(cache)
        }
    }
}
