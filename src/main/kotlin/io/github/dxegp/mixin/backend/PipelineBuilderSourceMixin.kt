package io.github.dxegp.mixin.backend

import com.llamalad7.mixinextras.injector.wrapoperation.Operation
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation
import com.llamalad7.mixinextras.sugar.Local
import com.mojang.renderpearl.api.pipeline.RenderPipeline
import com.mojang.renderpearl.api.pipeline.ShaderSource
import com.mojang.renderpearl.backend.api.BackendRenderPipeline
import com.mojang.renderpearl.backend.api.GpuDeviceBackend
import com.mojang.renderpearl.frontend.shaders.PipelineBuilder
import io.github.dxegp.d3d12.device.D3D12Device
import it.unimi.dsi.fastutil.objects.ReferenceArrayList
import org.spongepowered.asm.mixin.Final
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.Shadow
import org.spongepowered.asm.mixin.injection.At
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.function.Supplier

@Mixin(PipelineBuilder::class)
abstract class PipelineBuilderSourceMixin {
    @Shadow @Final
    private lateinit var backendDevice: GpuDeviceBackend

    @WrapOperation(method = ["compilePipeline"], remap = false, at = [At(value = "INVOKE",
        target = "Ljava/util/concurrent/CompletableFuture;supplyAsync(Ljava/util/function/Supplier;Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;")])
    private fun illusionKeepShaderSource(supplier: Supplier<Any>, executor: Executor,
        original: Operation<CompletableFuture<Any>>,
        @Local(argsOnly = true) source: ShaderSource,
    ): CompletableFuture<Any> {
        val device = backendDevice as? D3D12Device ?: return original.call(supplier, executor)
        val retainedExecutor = Executor { task ->
            val read = device.pipelines.retainShaderSource(source)
            try {
                executor.execute {
                    read.use { task.run() }
                }
            } catch (failure: Throwable) {
                try { read.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
                throw failure
            }
        }
        return original.call(supplier, retainedExecutor)
    }

    private companion object {
        @JvmStatic
        @WrapOperation(method = ["lambda\$compilePipeline\$0"], remap = false,
            at = [At(value = "INVOKE", target = "Lcom/mojang/renderpearl/backend/api/GpuDeviceBackend;compilePipeline(Lcom/mojang/renderpearl/backend/api/BackendRenderPipeline\$CreateInfo;)Lcom/mojang/renderpearl/backend/api/BackendRenderPipeline\$Pending;")])
        private fun illusionCompileWithSource(
            backend: GpuDeviceBackend,
            info: BackendRenderPipeline.CreateInfo,
            original: Operation<BackendRenderPipeline.Pending>,
            @Local(argsOnly = true) pipeline: RenderPipeline,
            @Local(argsOnly = true) source: ShaderSource,
            @Local shaders: ReferenceArrayList<BackendRenderPipeline.CreateInfo.Shader>,
        ): BackendRenderPipeline.Pending {
            if (backend !is D3D12Device) return original.call(backend, info)
            val frontendModules = AutoCloseable {
                try {
                    shaders.forEach { it.module().close() }
                } finally {
                    shaders.clear()
                }
            }
            return frontendModules.use { backend.pipelines.compilePipeline(info, pipeline, source) }
        }
    }
}
