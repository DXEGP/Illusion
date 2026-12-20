package io.github.dxegp.mixin.terrain

import com.mojang.renderpearl.api.textures.GpuSampler
import io.github.dxegp.render.terrain.D3D12TerrainSampler.wrap
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.ModifyVariable

/**
 * 只在**地形**的采样器参数上应用超分 mip bias。`renderGroup` / `renderOit` 是地形层的唯一入口，换成带 bias 的
 * 版本不会碰 GUI/实体共享的 sampler cache。
 */
@Mixin(ChunkSectionsToRender::class)
abstract class ChunkSectionsToRenderSamplerMixin {
    @ModifyVariable(method = ["renderGroup"], at = [At("HEAD")], argsOnly = true, name = ["sampler"])
    private fun `dxr_mc$biasGroupSampler`(sampler: GpuSampler): GpuSampler {
        val biased = wrap(sampler)
        return biased ?: sampler
    }

    @ModifyVariable(method = ["renderOit"], at = [At("HEAD")], argsOnly = true, name = ["sampler"])
    private fun `dxr_mc$biasOitSampler`(sampler: GpuSampler): GpuSampler {
        val biased = wrap(sampler)
        return biased ?: sampler
    }
}

