package io.github.dxegp.mixin.options

import com.llamalad7.mixinextras.injector.wrapoperation.Operation
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation
import io.github.dxegp.d3d12.backend.D3D12GraphicsApi
import net.minecraft.client.Options
import net.minecraft.client.PreferredGraphicsApi
import net.minecraft.network.chat.CommonComponents
import net.minecraft.network.chat.Component
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At

@Mixin(Options::class)
abstract class OptionsMixin {
    @WrapOperation(
        method = ["lambda\$new\$8(Lnet/minecraft/client/PreferredGraphicsApi;)Lnet/minecraft/client/gui/components/Tooltip;"],
        at = [At(value = "INVOKE", target = "Lnet/minecraft/network/chat/CommonComponents;joinLines(Ljava/util/Collection;)Lnet/minecraft/network/chat/Component;")],
    )
    private fun `dxr_mc$D3D12Tooltip`(
        lines: MutableCollection<Component>,
        original: Operation<Component>,
        value: PreferredGraphicsApi?,
    ): Component {
        if (D3D12GraphicsApi.isDx12(value)) {
            lines.add(CommonComponents.EMPTY)
            lines.add(D3D12GraphicsApi.dx12TooltipLine())
        }
        return original.call(lines)
    }
}
