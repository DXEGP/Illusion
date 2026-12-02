package io.github.dxegp.mixin.backend;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.pipeline.PipelineCache;
import com.mojang.jtracy.TracyClient;
import io.github.dxegp.d3d12.device.D3D12Device;
import io.github.dxegp.d3d12.shader.D3D12FallbackShaderSource;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.server.packs.resources.ResourceManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

/**
 * 把 `GameRenderer.preloadUiShader(ResourceManager)` 收到的 provider 交给 `D3D12FallbackShaderSource`。
 * **处理函数必须是 `static`**：目标方法本身是 static，Mixin 不允许非 static 回调注入 static 方法，会在
 * APPLY 阶段直接 fatal。调用时 `LoadingOverlay` 还没挂上，所以首次绘制 mojang_logo 之前 provider 必定已捕获。
 */
@Mixin(GameRenderer.class)
public class GameRendererPreloadUiShaderMixin {
    @Inject(method = "preloadUiShader", at = @At("HEAD"))
    private static void dxrmc$CaptureVanillaShaderProvider(ResourceManager resourceManager, CallbackInfo ci) {
        D3D12FallbackShaderSource.setProvider(resourceManager);
    }

    @WrapOperation(method = "preloadUiShader", at = @At(value = "INVOKE",
        target = "Lcom/mojang/blaze3d/systems/RenderSystem;setFallbackPipelineCache(Lcom/mojang/blaze3d/pipeline/PipelineCache;)V"))
    private static void dxr_mc$prewarmUiPipelines(PipelineCache cache, Operation<Void> original) {
        PipelineCacheReloadAccessor frontend = (PipelineCacheReloadAccessor) cache;
        if (frontend.illusionDevice() instanceof FrontendGpuDeviceBackendAccessor accessor
            && accessor.illusionBackend() instanceof D3D12Device device) {
            device.getPipelines().prewarmPipelines(frontend.illusionShaderSource(), TracyClient.isAvailable()
                ? List.of(RenderPipelines.GUI, RenderPipelines.GUI_TEXTURED, RenderPipelines.TRACY_BLIT)
                : List.of(RenderPipelines.GUI, RenderPipelines.GUI_TEXTURED));
        }
        original.call(cache);
    }
}
