package io.github.dxegp.mixin.backend

import com.llamalad7.mixinextras.injector.wrapoperation.Operation
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation
import com.mojang.renderpearl.api.buffers.GpuBuffer
import io.github.dxegp.d3d12.resource.D3D12GpuBuffer
import org.objectweb.asm.Opcodes
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Slice

@Mixin(targets = ["net.minecraft.client.renderer.StagedVertexBuffer\$GpuBufferPool"])
abstract class StagedVertexBufferPoolMixin {
    @WrapOperation(
        method = ["endFrame"],
        at = [At(value = "INVOKE", target = "Ljava/util/List;isEmpty()Z")],
        slice = [Slice(from = At(value = "FIELD",
            target = "Lnet/minecraft/client/renderer/StagedVertexBuffer\$GpuBufferPool;available:Ljava/util/List;",
            opcode = Opcodes.GETFIELD, ordinal = 0))],
        require = 1,
        allow = 1,
    )
    private fun illusionRetainAvailableBuffers(available: MutableList<GpuBuffer>, original: Operation<Boolean>): Boolean {
        if (available.firstOrNull() !is D3D12GpuBuffer) return original.call(available)

        // Vanilla moves buffers into available only after their fence completes.
        var retained = 0
        val iterator = available.iterator()
        while (iterator.hasNext()) {
            val buffer = iterator.next()
            if (buffer is D3D12GpuBuffer && buffer.size() == 256L * 1024 && retained < 2) {
                retained++
            } else {
                buffer.close()
                iterator.remove()
            }
        }
        return true
    }
}
