package io.github.dxegp.mixin.terrain

import io.github.dxegp.render.terrain.mesh.D3D12CompiledGeometryResult
import io.github.dxegp.render.terrain.mesh.D3D12SectionGeometry
import net.minecraft.client.renderer.chunk.SectionCompiler
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.Unique
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo

@Mixin(SectionCompiler.Results::class)
abstract class SectionCompilerResultsSourcesMixin : D3D12CompiledGeometryResult {
    @field:Unique
    @get:Unique
    @set:Unique
    override var compiledGeometry: D3D12SectionGeometry? = null

    @Inject(method = ["release"], at = [At("HEAD")])
    private fun D3D12ReleasePendingGeometry(callback: CallbackInfo) {
        compiledGeometry?.retire()
        compiledGeometry = null
    }
}
