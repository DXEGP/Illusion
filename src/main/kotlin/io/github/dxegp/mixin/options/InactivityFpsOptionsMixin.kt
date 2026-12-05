package io.github.dxegp.mixin.options

import com.llamalad7.mixinextras.injector.ModifyExpressionValue
import io.github.dxegp.client.compat.FpsLimitCompat
import io.github.dxegp.client.compat.InactivityFpsLimitOptions
import net.minecraft.client.InactivityFpsLimit
import net.minecraft.client.OptionInstance
import net.minecraft.client.Options
import org.objectweb.asm.Opcodes
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.Shadow
import org.spongepowered.asm.mixin.Unique
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo

@Mixin(Options::class)
internal abstract class InactivityFpsOptionsMixin : InactivityFpsLimitOptions {
    @Shadow abstract fun inactivityFpsLimit(): OptionInstance<InactivityFpsLimit>

    @Unique private var storedChoice: OptionInstance<FpsLimitCompat.Choice>? = null

    override val inactivityFpsLimitChoice: OptionInstance<FpsLimitCompat.Choice>
        get() {
            storedChoice?.let { return it }
            val original = inactivityFpsLimit()
            val tooltip = OptionInstanceAccessor::class.java.cast(original).`dxr_mc$tooltipSupplier`()
            return FpsLimitCompat.option(original, tooltip).also { storedChoice = it }
        }

    @ModifyExpressionValue(method = ["processDumpedOptions"], at = [At(value = "FIELD", opcode = Opcodes.GETFIELD,
        target = "Lnet/minecraft/client/Options;inactivityFpsLimit:Lnet/minecraft/client/OptionInstance;")])
    private fun illusionPersistInactivityFpsLimit(original: OptionInstance<InactivityFpsLimit>): OptionInstance<*> {
        val choice = inactivityFpsLimitChoice
        val vanilla = original.get()
        if (vanilla != choice.get().vanilla) {
            choice.set(if (vanilla == InactivityFpsLimit.MINIMIZED) FpsLimitCompat.Choice.MINIMIZED else FpsLimitCompat.Choice.AFK)
        }
        return choice
    }

    @Inject(method = ["load"], at = [At("RETURN")])
    private fun illusionLoadInactivityFpsLimit(callback: CallbackInfo) {
        val original = inactivityFpsLimit()
        val vanilla = inactivityFpsLimitChoice.get().vanilla
        if (original.get() != vanilla) original.set(vanilla)
    }
}
