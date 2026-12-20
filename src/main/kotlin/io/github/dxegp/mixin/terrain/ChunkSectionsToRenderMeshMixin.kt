package io.github.dxegp.mixin.terrain

import com.llamalad7.mixinextras.sugar.Local
import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.renderpearl.api.commands.RenderPass
import com.mojang.renderpearl.api.pipeline.RenderPipeline
import com.mojang.renderpearl.api.textures.GpuSampler
import com.mojang.renderpearl.api.textures.GpuTextureView
import io.github.dxegp.render.terrain.mesh.D3D12MeshDrawCapture
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.Unique
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo

@Mixin(ChunkSectionsToRender::class)
internal abstract class ChunkSectionsToRenderMeshMixin : D3D12MeshDrawCapture.FrameTerrain {
    @field:Unique
    override var terrainBatches: Map<ChunkSectionLayer, List<D3D12MeshDrawCapture.TerrainBatch>> = emptyMap()

    @Inject(method = ["renderLayers"], at = [At(value = "INVOKE",
        target = "Lnet/minecraft/client/renderer/chunk/ChunkSectionsToRender;render(Lnet/minecraft/client/renderer/chunk/ChunkSectionLayer;Lcom/mojang/renderpearl/api/commands/RenderPass;Lcom/mojang/renderpearl/api/buffers/GpuBuffer;Lcom/mojang/renderpearl/api/pipeline/IndexType;Lcom/mojang/renderpearl/api/pipeline/RenderPipeline;Lcom/mojang/renderpearl/api/pipeline/RenderPipeline;)V")])
    private fun D3D12RenderOwnedTerrain(layers: Array<ChunkSectionLayer>, sampler: GpuSampler, pass: RenderPass,
        atlas: GpuTextureView, lightmap: GpuTextureView, override: RenderPipeline?, multidrawOverride: RenderPipeline?,
        callback: CallbackInfo, @Local layer: ChunkSectionLayer) {
        val batches = terrainBatches[layer] ?: return
        val terrainPass = pass as D3D12MeshDrawCapture.TerrainPass
        pass.setPipeline(RenderSystem.getCompiledPipeline(multidrawOverride ?: layer.pipeline(true)))
        terrainPass.drawTerrainLayer(batches)
    }
}
