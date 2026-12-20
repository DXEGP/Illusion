package io.github.dxegp.mixin.terrain

import com.llamalad7.mixinextras.injector.wrapoperation.Operation
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation
import com.llamalad7.mixinextras.sugar.Local
import com.mojang.blaze3d.systems.RenderSystem
import io.github.dxegp.d3d12.device.isD3D12BackendActive
import io.github.dxegp.render.terrain.mesh.TerrainGeometryExtractionSource
import io.github.dxegp.render.terrain.mesh.TerrainSectionTarget
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import net.minecraft.client.renderer.chunk.CompiledSectionMesh
import net.minecraft.client.renderer.chunk.SectionCompiler
import net.minecraft.client.renderer.chunk.SectionMesh
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher.RenderSection.SectionTask
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher.RenderSection.SectionTask.SectionTaskResult
import org.spongepowered.asm.mixin.Final
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.Shadow
import org.spongepowered.asm.mixin.gen.Accessor
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

@Mixin(SectionRenderDispatcher.RenderSection::class)
abstract class SectionUploadTargetMixin : TerrainSectionTarget {
    @Shadow @Final private lateinit var `this$0`: SectionRenderDispatcher
    @Shadow abstract fun getSectionMesh(): SectionMesh
    @Shadow protected abstract fun releaseSectionMesh(mesh: SectionMesh)
    @Shadow protected abstract fun setSectionMesh(mesh: SectionMesh): SectionMesh

    @Shadow private var uploadedTime: Long = 0L

    @Inject(method = ["resortTransparency"], at = [At("HEAD")], cancellable = true, require = 1, allow = 1)
    private fun D3D12SkipTerrainResort(callback: CallbackInfo) {
        if (isD3D12BackendActive()) callback.cancel()
    }

    @Inject(method = ["reset"], at = [At(value = "INVOKE", target = "Ljava/util/concurrent/locks/ReentrantLock;lock()V")],
        cancellable = true, require = 1, allow = 1)
    private fun D3D12ResetSection(callback: CallbackInfo, @Local mesh: SectionMesh) {
        val dispatcher = terrainDispatcher ?: return
        if (mesh !== CompiledSectionMesh.UNCOMPILED && mesh !== CompiledSectionMesh.EMPTY) {
            if (!dispatcher.releasingView) return
            mesh.close()
        }
        uploadedTime = 0L
        callback.cancel()
    }

    override val terrainDispatcher get() = (`this$0` as TerrainGeometryExtractionSource).terrainGeometryDispatcher
    override fun currentTerrainMesh() = getSectionMesh()
    override fun publishTerrainMesh(mesh: SectionMesh) {
        val previous = setSectionMesh(mesh)
        if (previous !== CompiledSectionMesh.UNCOMPILED && previous !== CompiledSectionMesh.EMPTY) {
            releaseSectionMesh(previous)
        }
    }

    override fun discardTerrainMesh(mesh: SectionMesh) = releaseSectionMesh(mesh)
}

@Mixin(SectionTask::class)
interface SectionTaskUploadMixin {
    @Accessor("isCancelled") fun D3D12Cancellation(): AtomicBoolean
}

@Mixin(targets = ["net.minecraft.client.renderer.chunk.SectionRenderDispatcher\$RenderSection\$CompileTask"])
abstract class SectionCompileUploadMixin {
    @Shadow @Final private lateinit var `this$1`: SectionRenderDispatcher.RenderSection

    @Inject(method = ["doTask"], at = [At(value = "INVOKE", target = "Ljava/util/Map;isEmpty()Z")],
        cancellable = true, require = 1, allow = 1)
    private fun D3D12QueueCompiledSection(callback: CallbackInfoReturnable<SectionTaskResult>,
        @Local results: SectionCompiler.Results, @Local mesh: CompiledSectionMesh) {
        val section = `this$1` as TerrainSectionTarget
        val queue = section.terrainDispatcher?.uploads ?: return
        if (RenderSystem.isOnRenderThread()) return
        val cancelled = (this as SectionTaskUploadMixin).D3D12Cancellation()
        callback.returnValue = if (queue.submit(section, mesh, results, cancelled)) SectionTaskResult.SUCCESSFUL
            else SectionTaskResult.CANCELLED
    }
}

@Mixin(targets = ["net.minecraft.client.renderer.chunk.SectionRenderDispatcher\$RenderSection\$ResortTransparencyTask"])
abstract class SectionSortUploadMixin {
    @WrapOperation(method = ["doTask"], at = [At(value = "INVOKE",
        target = "Lnet/minecraft/client/renderer/chunk/SectionRenderDispatcher\$RenderSection;addSectionBuffersToUberBuffer(Lnet/minecraft/client/renderer/chunk/ChunkSectionLayer;Lnet/minecraft/client/renderer/chunk/CompiledSectionMesh;Ljava/nio/ByteBuffer;Ljava/nio/ByteBuffer;)Z")], require = 1)
    private fun D3D12QueueSortedIndices(section: SectionRenderDispatcher.RenderSection, layer: ChunkSectionLayer,
        mesh: CompiledSectionMesh, vertex: ByteBuffer?, index: ByteBuffer?, original: Operation<Boolean>): Boolean {
        val target = section as TerrainSectionTarget
        val queue = target.terrainDispatcher?.uploads
        if (queue == null || RenderSystem.isOnRenderThread()) return original.call(section, layer, mesh, vertex, index)
        check(layer == ChunkSectionLayer.TRANSLUCENT && vertex == null)
        return queue.submitSort(target, mesh, checkNotNull(index),
            (this as SectionTaskUploadMixin).D3D12Cancellation())
    }
}
