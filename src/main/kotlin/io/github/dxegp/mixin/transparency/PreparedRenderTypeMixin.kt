package io.github.dxegp.mixin.transparency

import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.renderpearl.api.commands.RenderPass
import com.mojang.renderpearl.api.pipeline.RenderPipeline
import io.github.dxegp.d3d12.device.isD3D12BackendActive
import io.github.dxegp.render.transparency.D3D12OitMaterials
import net.minecraft.client.renderer.StagedVertexBuffer
import net.minecraft.client.renderer.oit.OitPipelineSet
import net.minecraft.client.renderer.oit.OitStage
import net.minecraft.client.renderer.rendertype.PreparedRenderType
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.Shadow
import org.spongepowered.asm.mixin.gen.Invoker
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo

@Mixin(PreparedRenderType::class)
abstract class PreparedRenderTypeMixin {
    @Shadow
    abstract fun name(): String

    @Shadow
    abstract fun pipeline(): RenderPipeline

    @Shadow
    abstract fun oitPipelineSet(): OitPipelineSet?

    @Invoker("draw")
    protected abstract fun D3D12Draw(info: StagedVertexBuffer.ExecuteInfo, pass: RenderPass, pipeline: RenderPipeline)

    @Inject(method = ["drawFromBufferOit"], at = [At("HEAD")], cancellable = true, require = 1)
    private fun D3D12DrawConventionalMaterial(
        info: StagedVertexBuffer.ExecuteInfo, stage: OitStage, pass: RenderPass, callback: CallbackInfo,
    ) {
        if (oitPipelineSet() != null || !RenderSystem.isRenderingLevel || !isD3D12BackendActive()) return
        D3D12Draw(info, pass, D3D12OitMaterials.pipeline(name(), pipeline(), stage))
        callback.cancel()
    }
}
