package io.github.dxegp.mixin.options;

import net.minecraft.client.OptionInstance;
import net.minecraft.client.Options;
import net.minecraft.client.gui.screens.options.VideoSettingsScreen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** Kotlin 的 companion 调用会绕过 Mixin 改写的静态入口。 */
@Mixin(VideoSettingsScreen.class)
public interface VideoSettingsScreenOptionsAccessor {
    @Invoker("displayOptions")
    static OptionInstance<?>[] dxrmcDisplayOptions(Options options) {
        throw new AssertionError("mixin should have replaced VideoSettingsScreen.displayOptions");
    }

    @Invoker("qualityOptions")
    static OptionInstance<?>[] dxrmcQualityOptions(Options options) {
        throw new AssertionError("mixin should have replaced VideoSettingsScreen.qualityOptions");
    }

    @Invoker("preferenceOptions")
    static OptionInstance<?>[] dxrmcPreferenceOptions(Options options) {
        throw new AssertionError("mixin should have replaced VideoSettingsScreen.preferenceOptions");
    }
}
