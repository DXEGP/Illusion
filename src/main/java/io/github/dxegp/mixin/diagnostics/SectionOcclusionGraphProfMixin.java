package io.github.dxegp.mixin.diagnostics;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.dxegp.diagnostics.D3D12RenderProf;
import io.github.dxegp.diagnostics.SectionTreeProfile;
import java.util.List;
import net.minecraft.client.renderer.Octree;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher.RenderSection;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.SectionOcclusionGraph;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.ChunkLoadingRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** 可见性与遮挡图每帧更新的耗时。 */
@Mixin(SectionOcclusionGraph.class)
public class SectionOcclusionGraphProfMixin {
    @Inject(method = "update", at = @At("HEAD"), remap = false)
    private void D3D12ProfOcclusionHead(CameraRenderState camera, int fov, ChunkLoadingRenderState chunkLoadingRenderState, CallbackInfo ci) {
        D3D12RenderProf.begin(D3D12RenderProf.OCCLUSION);
    }

    @Inject(method = "update", at = @At("RETURN"), remap = false)
    private void D3D12ProfOcclusionReturn(CameraRenderState camera, int fov, ChunkLoadingRenderState chunkLoadingRenderState, CallbackInfo ci) {
        D3D12RenderProf.end(D3D12RenderProf.OCCLUSION);
    }

    @WrapOperation(method = "addSectionsInFrustum", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/renderer/Octree;visitNodes(Lnet/minecraft/client/renderer/Octree$OctreeVisitor;Lnet/minecraft/client/renderer/culling/Frustum;I)V"))
    private void D3D12RecordFrustum(Octree tree, Octree.OctreeVisitor visitor, Frustum offsetFrustum,
            int distance, Operation<Void> original, Frustum frustum, List<RenderSection> visible,
            List<RenderSection> nearby) {
        int reachable = ((SectionTreeProfile) tree).getReachableNonemptySections();
        int before = reachable >= 0 ? visible.size() : 0;
        original.call(tree, visitor, offsetFrustum, distance);
        if (reachable >= 0) D3D12RenderProf.recordSectionFrustum(reachable, visible.size() - before);
    }
}
