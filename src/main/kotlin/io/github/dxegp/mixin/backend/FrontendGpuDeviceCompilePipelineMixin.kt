package io.github.dxegp.mixin.backend

import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline
import com.mojang.renderpearl.api.pipeline.RenderPipeline
import com.mojang.renderpearl.api.pipeline.ShaderSource
import com.mojang.renderpearl.frontend.FrontendGpuDevice
import io.github.dxegp.d3d12.backend.D3D12PipelineBridge
import io.github.dxegp.d3d12.device.D3D12Device
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor

@Mixin(FrontendGpuDevice::class)
abstract class FrontendGpuDeviceCompilePipelineMixin {
    /** 后端只收到 SPIR-V 和状态，在这里登记原始 GLSL。 */
    @Inject(
        method = ["compilePipeline(Lcom/mojang/renderpearl/api/pipeline/RenderPipeline;" +
            "Lcom/mojang/renderpearl/api/pipeline/ShaderSource;Ljava/util/concurrent/Executor;)" +
            "Ljava/util/concurrent/CompletableFuture;"],
        at = [At("HEAD")], cancellable = true,
    )
    private fun `dxr_mc$registerPipeline`(
        pipeline: RenderPipeline,
        shaderSource: ShaderSource,
        executor: Executor,
        callback: CallbackInfoReturnable<CompletableFuture<CompiledRenderPipeline.Pending>>,
    ) {
        val device = (this as FrontendGpuDeviceBackendAccessor).illusionBackend() as? D3D12Device ?: return
        D3D12PipelineBridge.register(pipeline, shaderSource)
        device.pipelines.requestFrontendPipeline(shaderSource, pipeline)?.let { callback.returnValue = it }
    }

    @Inject(method = ["close"], at = [At("HEAD")])
    private fun `dxr_mc$stopFrontendWarmup`(callback: CallbackInfo) {
        val device = (this as FrontendGpuDeviceBackendAccessor).illusionBackend() as? D3D12Device ?: return
        device.pipelines.stopFrontendWarmup()
    }
}
