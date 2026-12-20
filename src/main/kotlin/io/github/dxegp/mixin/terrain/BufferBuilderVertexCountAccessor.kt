package io.github.dxegp.mixin.terrain

import com.mojang.blaze3d.vertex.BufferBuilder
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.gen.Accessor

@Mixin(BufferBuilder::class)
interface BufferBuilderVertexCountAccessor {
    @Accessor("vertices")
    fun illusionVertexCount(): Int
}
