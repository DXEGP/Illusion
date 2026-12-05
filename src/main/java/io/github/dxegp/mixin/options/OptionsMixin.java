package io.github.dxegp.mixin.options;

import io.github.dxegp.d3d12.backend.D3D12GraphicsApi;

import java.util.ArrayList;

import net.minecraft.client.OptionInstance;
import net.minecraft.client.Options;
import net.minecraft.client.PreferredGraphicsApi;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

/**
 * 给追加的 D3D12 后端条目补上和 Vulkan 同样的「实验性」tooltip。必须挂七参 {@code OptionInstance} 构造（图形
 * 选项用的就是这个重载），且包装器要写成**原始类型** {@code TooltipSupplier}：泛型 lambda 会对非图形选项 emit
 * {@code checkcast}，一次 ClassCastException 就够让游戏起不来。
 */
@Mixin(Options.class)
public abstract class OptionsMixin {
    @Final @Shadow private static Component TOOLTIP_NEEDS_RESTART;

    @Final @Shadow private static Component GRAPHICS_API_TOOLTIP;

    @Shadow private PreferredGraphicsApi preferredGraphicsBackendFromStartup;

    @ModifyArg(
            method = "<init>", at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/client/OptionInstance;" +
                            "<init>(Ljava/lang/String;" +
                            "Lnet/minecraft/client/OptionInstance$TooltipSupplier;" +
                            "Lnet/minecraft/client/OptionInstance$CaptionBasedToString;" +
                            "Lnet/minecraft/client/OptionInstance$ValueSet;" +
                            "Lcom/mojang/serialization/Codec;" +
                            "Ljava/lang/Object;" +
                            "Lnet/minecraft/client/OptionInstance$ValueUpdateListener;)V"),
            index = 1)
    private OptionInstance.TooltipSupplier dxr_mc$D3D12Tooltip(OptionInstance.TooltipSupplier original) {
        return (Object value) -> {
            if (!D3D12GraphicsApi.isDx12(value)) return original.apply(value);

            ArrayList<Component> lines = new ArrayList<>();

            if (value != this.preferredGraphicsBackendFromStartup) {
                lines.add(TOOLTIP_NEEDS_RESTART);
                lines.add(CommonComponents.EMPTY);
            }

            lines.add(GRAPHICS_API_TOOLTIP);
            lines.add(CommonComponents.EMPTY);
            lines.add(D3D12GraphicsApi.dx12TooltipLine());

            return Tooltip.create(CommonComponents.joinLines(lines));
        };
    }
}
