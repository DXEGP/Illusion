package io.github.dxegp.mixin.temporal

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod
import com.llamalad7.mixinextras.injector.wrapoperation.Operation
import com.mojang.blaze3d.vertex.VertexConsumer
import io.github.dxegp.d3d12.device.isD3D12BackendActive
import io.github.dxegp.render.temporal.D3D12Temporal
import io.github.dxegp.render.temporal.D3D12ParticleMotionCapture
import net.minecraft.client.particle.SingleQuadParticle
import net.minecraft.client.renderer.state.level.QuadParticleRenderState
import net.minecraft.client.renderer.state.level.QuadParticleRenderState.ParticleConsumer
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.Unique
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.ModifyArg
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo

@Mixin(QuadParticleRenderState::class)
abstract class QuadParticleRenderStateMotionMixin {
    @Unique
    private val illusionParticlePacked = D3D12ParticleMotionCapture.PackedState()

    @Inject(method = ["add"], at = [At("RETURN")])
    private fun illusionAddParticle(layer: SingleQuadParticle.Layer,
        x: Float, y: Float, z: Float, xRot: Float, yRot: Float, zRot: Float, wRot: Float,
        scale: Float, u0: Float, u1: Float, v0: Float, v1: Float,
        color: Int, light: Int, callback: CallbackInfo) {
        if (isD3D12BackendActive() && D3D12Temporal.captureParticleMotion) illusionParticlePacked.add(layer)
    }

    @Inject(method = ["clear"], at = [At("RETURN")])
    private fun illusionClearParticles(callback: CallbackInfo) {
        illusionParticlePacked.clear()
    }

    @WrapMethod(method = ["buildLayer"])
    private fun illusionBuildParticleLayer(layer: SingleQuadParticle.Layer, builder: VertexConsumer,
        original: Operation<Void?>) {
        illusionParticlePacked.build(layer) { original.call(layer, builder) }
    }

    @ModifyArg(method = ["buildLayer"], at = [At(value = "INVOKE",
        target = "Lnet/minecraft/client/renderer/state/level/QuadParticleRenderState\$Storage;" +
            "forEachParticle(Lnet/minecraft/client/renderer/state/level/QuadParticleRenderState\$ParticleConsumer;)V")],
        index = 0, require = 1, allow = 1)
    private fun illusionParticleConsumer(original: ParticleConsumer): ParticleConsumer = illusionParticlePacked.consumer(original)
}
