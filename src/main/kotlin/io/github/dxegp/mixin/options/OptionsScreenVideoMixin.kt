package io.github.dxegp.mixin.options

import io.github.dxegp.client.settings.D3D12VideoSettingsScreen
import io.github.dxegp.render.presentation.D3D12HdrPresentation.isAvailable
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.screens.Screen
import net.minecraft.client.gui.screens.options.OptionsScreen
import net.minecraft.network.chat.Component
import org.spongepowered.asm.mixin.Final
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.Shadow
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable
import java.util.function.Supplier

/**
 * 只把标题等于 `VIDEO` 的那个按钮换成自绘视频设置界面，其余原样返回。判据
 * [isAvailable] 只在 D3D12 设备建起来后为真，回退到原版后端时仍走原版界面。
 */
@Mixin(OptionsScreen::class)
abstract class OptionsScreenVideoMixin(title: Component) : Screen(title) {
    @Inject(method = ["openScreenButton"], at = [At("HEAD")], cancellable = true)
    private fun `dxrmc$replaceVideoSettingsScreen`(
        title: Component,
        supplier: Supplier<Screen>,
        cir: CallbackInfoReturnable<Button>,
    ) {
        if (!isAvailable()) return
        if (title.string != VIDEO.string) return

        val minecraft = Minecraft.getInstance()
        cir.returnValue = Button.builder(title) {
            minecraft.setScreenAndShow(D3D12VideoSettingsScreen(this))
        }.build()
    }

    private companion object {
        @Shadow @Final private lateinit var VIDEO: Component
    }
}
