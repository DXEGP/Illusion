package io.github.dxegp.mixin.client

import com.llamalad7.mixinextras.injector.ModifyExpressionValue
import io.github.dxegp.d3d12.device.isD3D12BackendActive
import io.github.dxegp.render.compilation.VanillaPipelineCompiler
import net.minecraft.client.gui.screens.LevelLoadingScreen
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At

@Mixin(LevelLoadingScreen::class)
abstract class LevelShaderWarmupMixin {
    @ModifyExpressionValue(method = ["tick"], at = [At(value = "INVOKE",
        target = "Lnet/minecraft/client/multiplayer/LevelLoadTracker;isLevelReady()Z")])
    private fun D3D12ReadyToClose(ready: Boolean): Boolean =
        ready && (!isD3D12BackendActive() || !VanillaPipelineCompiler.requestWorldPipelines())
}
