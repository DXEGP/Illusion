package io.github.dxegp.client.compat

import io.github.dxegp.d3d12.device.isD3D12BackendActive
import net.minecraft.client.InactivityFpsLimit
import net.minecraft.client.OptionInstance
import net.minecraft.client.Options
import net.minecraft.client.gui.components.Tooltip
import net.minecraft.network.chat.Component
import net.minecraft.util.StringRepresentable

internal interface InactivityFpsLimitOptions {
    val inactivityFpsLimitChoice: OptionInstance<FpsLimitCompat.Choice>
}

internal object FpsLimitCompat {
    enum class Choice(val vanilla: InactivityFpsLimit) : StringRepresentable {
        MINIMIZED(InactivityFpsLimit.MINIMIZED),
        AFK(InactivityFpsLimit.AFK),
        NEVER(InactivityFpsLimit.AFK);

        override fun getSerializedName(): String = if (this == NEVER) "never" else vanilla.serializedName
    }

    private val codec = StringRepresentable.fromEnum { Choice.entries.toTypedArray() }

    fun option(
        original: OptionInstance<InactivityFpsLimit>,
        tooltip: OptionInstance.TooltipSupplier<Any>,
    ): OptionInstance<Choice> = OptionInstance(
        "options.inactivityFpsLimit",
        { value ->
            if (value == Choice.NEVER) Tooltip.create(Component.translatable("options.inactivityFpsLimit.never.tooltip"))
            else tooltip.apply(value.vanilla)
        },
        { _, value ->
            if (value == Choice.NEVER) Component.translatable("options.inactivityFpsLimit.never")
            else value.vanilla.caption()
        },
        OptionInstance.Enum(Choice.entries, codec),
        Choice.AFK,
        { original.set(it.vanilla) },
    )

    fun visibleOption(options: Options, original: OptionInstance<InactivityFpsLimit>): OptionInstance<*> =
        if (isD3D12BackendActive()) (options as InactivityFpsLimitOptions).inactivityFpsLimitChoice else original

    fun isUnlimited(options: Options): Boolean =
        isD3D12BackendActive() && (options as InactivityFpsLimitOptions).inactivityFpsLimitChoice.get() == Choice.NEVER
}
