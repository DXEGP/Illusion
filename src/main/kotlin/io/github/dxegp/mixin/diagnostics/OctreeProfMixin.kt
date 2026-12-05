package io.github.dxegp.mixin.diagnostics

import com.llamalad7.mixinextras.injector.ModifyReturnValue
import io.github.dxegp.d3d12.device.isD3D12BackendActive
import io.github.dxegp.diagnostics.D3D12RenderProf
import io.github.dxegp.diagnostics.SectionTreeProfile
import net.minecraft.client.renderer.Octree
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.Unique
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo

@Mixin(Octree::class)
abstract class OctreeProfMixin : SectionTreeProfile {
    @Unique private var d3d12ReachableSections = 0

    override val reachableNonemptySections: Int get() = d3d12ReachableSections

    @Inject(method = ["<init>"], at = [At("RETURN")])
    private fun D3D12InitializeSectionCount(ci: CallbackInfo) {
        d3d12ReachableSections = if (D3D12RenderProf.ENABLED && isD3D12BackendActive()) 0 else -1
    }

    @ModifyReturnValue(method = ["add"], at = [At("RETURN")])
    private fun D3D12CountUniqueSection(added: Boolean): Boolean {
        if (added && d3d12ReachableSections >= 0) d3d12ReachableSections++
        return added
    }
}
