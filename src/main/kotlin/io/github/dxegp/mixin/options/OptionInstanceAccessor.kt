package io.github.dxegp.mixin.options

import net.minecraft.client.OptionInstance
import net.minecraft.client.OptionInstance.TooltipSupplier
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.gen.Accessor

/** 读 `OptionInstance.tooltip`：26.3 只有它还私有（`caption` / `toString` 已是 public）。  */
@Mixin(OptionInstance::class)
interface OptionInstanceAccessor {
    /** 提示随取值变化：必须把当前取值传进去才能拿到 `Tooltip`。  */
    @Accessor("tooltip")
    fun `dxr_mc$tooltipSupplier`(): TooltipSupplier<Any>
}
