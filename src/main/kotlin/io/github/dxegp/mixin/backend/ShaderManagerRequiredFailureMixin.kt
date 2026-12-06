package io.github.dxegp.mixin.backend

import com.llamalad7.mixinextras.injector.wrapoperation.Operation
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation
import com.mojang.blaze3d.systems.RenderSystem
import io.github.dxegp.d3d12.device.D3D12Device
import io.github.dxegp.diagnostics.IllusionLogger
import net.minecraft.CrashReport
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.ShaderManager
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At

@Mixin(ShaderManager::class)
abstract class ShaderManagerRequiredFailureMixin {
    @WrapOperation(
        method = ["apply(Lcom/mojang/renderpearl/api/device/GpuDevice;" +
            "Lnet/minecraft/client/renderer/ShaderManager\$PendingResults;)V"],
        at = [At(value = "NEW", target = "java/lang/RuntimeException")],
    )
    private fun `dxr_mc$crashOnRequiredPipelineFailure`(
        message: String?,
        original: Operation<RuntimeException>,
    ): RuntimeException {
        val failure = original.call(message)
        if (message?.startsWith("Failed to load required shader programs") != true) return failure

        val backend = (RenderSystem.tryGetDevice() as? FrontendGpuDeviceBackendAccessor)?.illusionBackend()
        if (backend is D3D12Device && backend.pipelines.hasPublishedPipelineCache()) {
            IllusionLogger.errorMessage("Required pipeline reload failed, keeping published cache")
            IllusionLogger.debugMessage(message)
            return failure
        }

        IllusionLogger.errorMessage("Initial required pipeline load failed")
        Minecraft.getInstance().delayCrash(CrashReport.forThrowable(failure, "Loading required render pipelines"))
        return failure
    }
}
