package io.github.dxegp.mixin.temporal

import com.llamalad7.mixinextras.injector.wrapoperation.Operation
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation
import io.github.dxegp.d3d12.device.isD3D12BackendActive
import io.github.dxegp.render.temporal.D3D12Temporal
import io.github.dxegp.render.temporal.D3D12ParticleMotionCapture
import net.minecraft.client.Camera
import net.minecraft.client.particle.QuadParticleGroup
import net.minecraft.client.particle.SingleQuadParticle
import net.minecraft.client.renderer.state.level.QuadParticleRenderState
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At

@Mixin(QuadParticleGroup::class)
abstract class QuadParticleGroupMotionMixin {
    @WrapOperation(method = ["extractRenderState"], at = [At(value = "INVOKE",
        target = "Lnet/minecraft/client/particle/SingleQuadParticle;extract(Lnet/minecraft/client/renderer/state/level/QuadParticleRenderState;Lnet/minecraft/client/Camera;F)V")])
    private fun illusionExtractParticle(particle: SingleQuadParticle, state: QuadParticleRenderState,
        camera: Camera, partialTick: Float, original: Operation<Void?>) {
        if (isD3D12BackendActive() && D3D12Temporal.captureParticleMotion) {
            D3D12ParticleMotionCapture.extract(particle) { original.call(particle, state, camera, partialTick) }
        } else original.call(particle, state, camera, partialTick)
    }
}
