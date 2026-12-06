package io.github.dxegp.mixin.diagnostics

import com.llamalad7.mixinextras.injector.wrapoperation.Operation
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation
import io.github.dxegp.diagnostics.D3D12RenderProf
import io.github.dxegp.diagnostics.SectionTreeProfile
import net.minecraft.client.renderer.Octree
import net.minecraft.client.renderer.SectionOcclusionGraph
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher.RenderSection
import net.minecraft.client.renderer.culling.Frustum
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo

@Mixin(SectionOcclusionGraph::class)
abstract class SectionOcclusionGraphProfMixin {
    @Inject(method = ["update"], at = [At("HEAD")], remap = false)
    private fun D3D12ProfOcclusionHead(callback: CallbackInfo) {
        D3D12RenderProf.begin(D3D12RenderProf.OCCLUSION)
    }

    @Inject(method = ["update"], at = [At("RETURN")], remap = false)
    private fun D3D12ProfOcclusionReturn(callback: CallbackInfo) {
        D3D12RenderProf.end(D3D12RenderProf.OCCLUSION)
    }

    @WrapOperation(
        method = ["addSectionsInFrustum"],
        at = [At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/Octree;visitNodes(" +
            "Lnet/minecraft/client/renderer/Octree\$OctreeVisitor;Lnet/minecraft/client/renderer/culling/Frustum;I)V")],
    )
    private fun D3D12RecordFrustum(
        tree: Octree,
        visitor: Octree.OctreeVisitor,
        offsetFrustum: Frustum,
        distance: Int,
        original: Operation<Unit>,
        frustum: Frustum,
        visible: List<RenderSection>,
        nearby: List<RenderSection>,
    ) {
        val reachable = SectionTreeProfile::class.java.cast(tree).reachableNonemptySections
        val before = if (reachable >= 0) visible.size else 0
        original.call(tree, visitor, offsetFrustum, distance)
        if (reachable >= 0) D3D12RenderProf.recordSectionFrustum(reachable, visible.size - before)
    }
}
