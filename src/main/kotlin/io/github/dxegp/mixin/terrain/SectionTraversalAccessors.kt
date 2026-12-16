package io.github.dxegp.mixin.terrain

import com.llamalad7.mixinextras.injector.wrapoperation.Operation
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation
import io.github.dxegp.d3d12.device.isD3D12BackendActive
import io.github.dxegp.render.terrain.mesh.D3D12SectionCopy
import net.minecraft.client.renderer.chunk.RenderRegionCache
import net.minecraft.client.renderer.chunk.RenderSectionRegion
import net.minecraft.client.renderer.chunk.SectionCopy
import net.minecraft.client.renderer.chunk.VisGraph
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.chunk.LevelChunk
import net.minecraft.world.level.chunk.PalettedContainer
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.gen.Accessor
import org.spongepowered.asm.mixin.gen.Invoker
import org.spongepowered.asm.mixin.injection.At
import java.util.BitSet

@Mixin(RenderRegionCache::class)
abstract class RenderRegionCacheMixin {
    private companion object {
        @JvmStatic
        @WrapOperation(method = ["lambda\$getSectionDataCopy\$0"], at = [At(value = "NEW",
            target = "net/minecraft/client/renderer/chunk/SectionCopy")], require = 1, allow = 1)
        private fun D3D12CreateSectionCopy(chunk: LevelChunk, index: Int, original: Operation<SectionCopy>): SectionCopy =
            if (isD3D12BackendActive()) D3D12SectionCopy(chunk, index) else original.call(chunk, index)
    }
}

@Mixin(RenderSectionRegion::class)
interface RenderSectionRegionAccessor {
    @Invoker("getSection")
    fun D3D12Section(x: Int, y: Int, z: Int): SectionCopy
}

@Mixin(SectionCopy::class)
interface SectionCopyAccessor {
    @Accessor("debug")
    fun D3D12DebugLevel(): Boolean

    @Accessor("section")
    fun D3D12Blocks(): PalettedContainer<BlockState>?
}

@Mixin(PalettedContainer::class)
interface SectionPaletteAccessor<T : Any> {
    @Accessor("data")
    fun D3D12Palette(): PalettedContainer.Data<T>
}

@Mixin(VisGraph::class)
interface VisGraphAccessor {
    @Accessor("bitSet")
    fun D3D12OpaqueBlocks(): BitSet

    @Accessor("empty")
    fun D3D12EmptyCount(): Int

    @Accessor("empty")
    fun D3D12SetEmptyCount(count: Int)
}
