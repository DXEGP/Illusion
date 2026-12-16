package io.github.dxegp.mixin.terrain

import io.github.dxegp.d3d12.device.isD3D12BackendActive
import io.github.dxegp.render.terrain.mesh.D3D12ModelParts
import it.unimi.dsi.fastutil.objects.ObjectArrayList
import net.minecraft.client.renderer.block.ModelBlockRenderer
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart
import org.spongepowered.asm.mixin.Final
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.Shadow
import org.spongepowered.asm.mixin.Unique
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.ModifyVariable
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo

@Mixin(ModelBlockRenderer::class)
internal abstract class ModelBlockRendererPartsMixin : D3D12ModelParts.Owner {
    @Shadow @Final private lateinit var parts: List<BlockStateModelPart>
    @Shadow @Final private var cull = false
    @Unique private var d3d12ModelParts: D3D12ModelParts? = null

    override val terrainModelParts get() = d3d12ModelParts

    @Inject(method = ["<init>"], at = [At("RETURN")])
    private fun D3D12BorrowModelParts(callback: CallbackInfo) {
        if (cull && isD3D12BackendActive() && parts.javaClass === ObjectArrayList::class.java) {
            d3d12ModelParts = D3D12ModelParts(parts)
        }
    }

    @ModifyVariable(method = ["tesselateAmbientOcclusion", "tesselateFlat"], at = [At("HEAD")],
        argsOnly = true, ordinal = 0, require = 2, allow = 2)
    private fun D3D12IterateModelParts(original: List<BlockStateModelPart>): List<BlockStateModelPart> {
        val view = d3d12ModelParts ?: return original
        return if (view.source === original) view else original
    }
}
