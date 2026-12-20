package io.github.dxegp.mixin.terrain

import com.llamalad7.mixinextras.sugar.Local
import io.github.dxegp.d3d12.device.isD3D12BackendActive
import io.github.dxegp.render.terrain.mesh.D3D12TerrainTintSamples
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.core.BlockPos
import net.minecraft.world.level.ColorResolver
import net.minecraft.world.level.biome.BiomeManager
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.Unique
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable

@Mixin(ClientLevel::class)
abstract class ClientLevelTintMixin {
    @Unique private var d3d12TintSamples: D3D12TerrainTintSamples? = null

    @Inject(method = ["<init>"], at = [At("RETURN")])
    private fun D3D12InitTintSamples(callback: CallbackInfo, @Local(argsOnly = true) biomeZoomSeed: Long) {
        if (!isD3D12BackendActive()) return
        val level = ClientLevel::class.java.cast(this)
        if (level.javaClass != ClientLevel::class.java) return
        val source = level.biomeManager
        if (source.javaClass == BiomeManager::class.java) d3d12TintSamples = D3D12TerrainTintSamples(source, biomeZoomSeed)
    }

    @Inject(method = ["calculateBlockTint"], at = [At(value = "NEW", target = "net/minecraft/core/Cursor3D")],
        cancellable = true, require = 1, allow = 1)
    private fun D3D12BlendTint(pos: BlockPos, resolver: ColorResolver, callback: CallbackInfoReturnable<Int>,
        @Local(ordinal = 0) radius: Int) {
        val samples = d3d12TintSamples ?: return
        if (radius in 1..7) callback.returnValue = samples.blend(pos, radius, resolver)
    }
}
