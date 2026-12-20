package io.github.dxegp.mixin.client

import com.mojang.blaze3d.platform.FramerateLimitTracker
import com.mojang.blaze3d.platform.FramerateLimitTracker.FramerateThrottleReason
import io.github.dxegp.client.compat.FpsLimitCompat
import io.github.dxegp.d3d12.device.isD3D12BackendActive
import net.minecraft.client.Options
import org.spongepowered.asm.mixin.Final
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.Shadow
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable

@Mixin(FramerateLimitTracker::class)
class FpsLimitTrackerMixin {
    @Shadow @Final private lateinit var options: Options

    @Inject(method = ["getFramerateLimit"], at = [At("HEAD")], cancellable = true)
    private fun illusionUnlimitedFramerate(result: CallbackInfoReturnable<Int>) {
        if (FpsLimitCompat.isUnlimited(options) && !isD3D12BackendActive()) {
            result.returnValue = Options.UNLIMITED_FRAMERATE_CUTOFF
        }
    }

    @Inject(method = ["getThrottleReason"], at = [At("HEAD")], cancellable = true)
    private fun illusionSkipThrottle(result: CallbackInfoReturnable<FramerateThrottleReason>) {
        if (FpsLimitCompat.isUnlimited(options)) result.returnValue = FramerateThrottleReason.NONE
    }
}
