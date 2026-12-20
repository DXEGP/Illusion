package io.github.dxegp.mixin.terrain

import com.llamalad7.mixinextras.injector.wrapoperation.Operation
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation
import io.github.dxegp.d3d12.device.isD3D12BackendActive
import io.github.dxegp.render.terrain.mesh.D3D12SectionUpdateTracker
import net.minecraft.client.SectionUpdateTracker
import net.minecraft.client.renderer.extract.LevelExtractor
import net.minecraft.world.level.LevelHeightAccessor
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At

@Mixin(LevelExtractor::class)
abstract class LevelExtractorSectionMixin {
    @WrapOperation(method = ["allChanged"], at = [At(value = "NEW",
        target = "net/minecraft/client/SectionUpdateTracker")], require = 1, allow = 1)
    private fun D3D12CreateSectionTracker(level: LevelHeightAccessor, distance: Int,
        original: Operation<SectionUpdateTracker>): SectionUpdateTracker =
        if (isD3D12BackendActive()) D3D12SectionUpdateTracker(level, distance) else original.call(level, distance)
}
