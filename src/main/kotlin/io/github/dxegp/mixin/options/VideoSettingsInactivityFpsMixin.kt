package io.github.dxegp.mixin.options

import com.llamalad7.mixinextras.injector.wrapoperation.Operation
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation
import io.github.dxegp.client.compat.FpsLimitCompat
import net.minecraft.client.InactivityFpsLimit
import net.minecraft.client.OptionInstance
import net.minecraft.client.Options
import net.minecraft.client.gui.screens.options.VideoSettingsScreen
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At

@Mixin(VideoSettingsScreen::class)
abstract class VideoSettingsInactivityFpsMixin {
    private companion object {
        @JvmStatic
        @WrapOperation(method = ["displayOptions"], at = [At(value = "INVOKE",
            target = "Lnet/minecraft/client/Options;inactivityFpsLimit()Lnet/minecraft/client/OptionInstance;")])
        private fun illusionInactivityFpsOption(options: Options,
            original: Operation<OptionInstance<InactivityFpsLimit>>): OptionInstance<*> =
            FpsLimitCompat.visibleOption(options, original.call(options))
    }
}
