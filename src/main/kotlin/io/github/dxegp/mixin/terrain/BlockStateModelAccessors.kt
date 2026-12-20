package io.github.dxegp.mixin.terrain

import net.minecraft.client.renderer.block.dispatch.BlockStateModel
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart
import net.minecraft.client.renderer.block.dispatch.SingleVariant
import net.minecraft.client.renderer.block.dispatch.WeightedVariants
import net.minecraft.util.random.WeightedList
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.gen.Accessor

@Mixin(SingleVariant::class)
interface SingleVariantAccessor {
    @Accessor("model")
    fun D3D12ModelPart(): BlockStateModelPart
}

@Mixin(WeightedVariants::class)
interface WeightedVariantsAccessor {
    @Accessor("list")
    fun D3D12Variants(): WeightedList<BlockStateModel>
}
