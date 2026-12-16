package io.github.dxegp.mixin.backend

import com.llamalad7.mixinextras.injector.wrapoperation.Operation
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation
import com.mojang.renderpearl.api.commands.CommandEncoder
import com.mojang.renderpearl.api.commands.GpuFence
import com.mojang.renderpearl.frontend.FrontendCommandEncoder
import io.github.dxegp.d3d12.command.D3D12CommandEncoderBackend
import net.minecraft.client.renderer.MappableRingBuffer
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At

@Mixin(MappableRingBuffer::class)
abstract class MappableRingBufferMixin {
    @WrapOperation(method = ["rotate"], at = [At(value = "INVOKE",
        target = "Lcom/mojang/renderpearl/api/commands/CommandEncoder;createFence()Lcom/mojang/renderpearl/api/commands/GpuFence;")],
        require = 1, allow = 1)
    private fun D3D12RingFence(encoder: CommandEncoder, original: Operation<GpuFence>): GpuFence {
        val backend = (encoder as? FrontendCommandEncoder)?.backend() as? D3D12CommandEncoderBackend
        return backend?.pendingRingFence() ?: original.call(encoder)
    }
}
