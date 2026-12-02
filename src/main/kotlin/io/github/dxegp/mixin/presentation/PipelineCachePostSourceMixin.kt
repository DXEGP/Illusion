package io.github.dxegp.mixin.presentation

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod
import com.llamalad7.mixinextras.injector.wrapoperation.Operation
import com.mojang.blaze3d.pipeline.PipelineCache
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline
import com.mojang.renderpearl.api.pipeline.RenderPipeline
import com.mojang.renderpearl.api.pipeline.ShaderSource
import io.github.dxegp.d3d12.device.D3D12Device
import io.github.dxegp.mixin.backend.FrontendGpuDeviceBackendAccessor
import io.github.dxegp.mixin.backend.PipelineCacheReloadAccessor
import io.github.dxegp.render.presentation.display.DisplayPostSources
import org.spongepowered.asm.mixin.Final
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.Shadow
import org.spongepowered.asm.mixin.injection.At
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation

@Mixin(PipelineCache::class)
abstract class PipelineCachePostSourceMixin {
    @Shadow @Final private lateinit var shaderSource: ShaderSource

    @WrapMethod(method = ["get"])
    private fun illusionRecordPostSource(pipeline: RenderPipeline,
        original: Operation<CompiledRenderPipeline?>): CompiledRenderPipeline? {
        val compiled = original.call(pipeline) ?: return null
        DisplayPostSources.recordCompiledSource(pipeline, compiled, shaderSource)
        return compiled
    }

    @WrapOperation(method = ["close"], at = [At(value = "INVOKE",
        target = "Lcom/mojang/renderpearl/api/pipeline/ShaderSource;close()V")])
    private fun illusionRetireShaderSource(source: ShaderSource, original: Operation<Unit>) {
        val frontend = this as PipelineCacheReloadAccessor
        val backend = (frontend.illusionDevice() as? FrontendGpuDeviceBackendAccessor)?.illusionBackend() as? D3D12Device
        if (backend == null) original.call(source) else backend.pipelines.closeShaderSource(source)
    }
}
