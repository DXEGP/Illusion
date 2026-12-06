package io.github.dxegp.mixin.options;

import net.minecraft.client.PreferredGraphicsApi;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** Mixin 通过静态工厂调用枚举构造器。 */
@Mixin(PreferredGraphicsApi.class)
public interface PreferredGraphicsApiAccessor {
    @Invoker("<init>")
    static PreferredGraphicsApi dxr_mc$create(String enumName, int ordinal, String serializedName, String captionKey) {
        throw new AssertionError("Mixin invoker was not transformed");
    }
}
