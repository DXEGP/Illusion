package io.github.dxegp.mixin.terrain

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod
import com.llamalad7.mixinextras.injector.wrapoperation.Operation
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation
import com.llamalad7.mixinextras.sugar.Local
import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.blaze3d.vertex.StagingBuffer
import com.mojang.blaze3d.vertex.UberGpuBuffer
import com.mojang.renderpearl.api.buffers.GpuBuffer
import io.github.dxegp.render.terrain.mesh.D3D12TerrainVertexBuffer
import io.github.dxegp.render.terrain.mesh.TerrainGeometryAllocations
import io.github.dxegp.d3d12.device.isD3D12BackendActive
import io.github.dxegp.render.terrain.mesh.TerrainGeometryExtractionSource
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import net.minecraft.client.renderer.chunk.SectionMesh
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher
import org.spongepowered.asm.mixin.Final
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.Shadow
import org.spongepowered.asm.mixin.Unique
import org.spongepowered.asm.mixin.injection.At
import java.util.concurrent.locks.Condition
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

@Mixin(SectionRenderDispatcher::class)
abstract class SectionGeometryAllocationMixin : TerrainGeometryExtractionSource {
    @Shadow @Final private lateinit var copyLock: ReentrantLock
    @Unique private var illusionGeometryDispatcher: TerrainGeometryAllocations.Dispatcher? = null
    @Unique private var d3d12UploadFinished: Condition? = null
    @Unique private var d3d12Uploading = false

    @WrapMethod(method = ["uploadTerrainBuffersToGpu"])
    private fun D3D12UploadTerrain(original: Operation<Void?>) {
        if (illusionGeometryDispatcher == null) {
            original.call()
            return
        }
        RenderSystem.assertOnRenderThread()
        copyLock.withLock {
            val dispatcher = checkNotNull(illusionGeometryDispatcher)
            if (dispatcher.uploads.isClosed) return
            check(!d3d12Uploading)
            d3d12Uploading = true
            try {
                dispatcher.prepareUploads()
                original.call()
            } finally {
                d3d12Uploading = false
                d3d12UploadFinished?.signalAll()
            }
        }
    }

    @WrapMethod(method = ["dispose"])
    private fun D3D12DisposeTerrain(original: Operation<Void?>) {
        if (illusionGeometryDispatcher == null) {
            original.call()
            return
        }
        copyLock.withLock {
            val dispatcher = checkNotNull(illusionGeometryDispatcher)
            awaitTerrainRecording()
            if (dispatcher.uploads.isClosed) return
            dispatcher.close()
            original.call()
        }
    }

    @WrapOperation(method = ["lambda\$new\$0"],
        at = [At(value = "NEW", target = "com/mojang/blaze3d/vertex/UberGpuBuffer")], require = 2)
    private fun illusionAttachGeometryHeap(name: String, usage: Int, size: Int, alignment: Int, staging: StagingBuffer,
        original: Operation<UberGpuBuffer<SectionMesh>>,
        @Local(argsOnly = true) layer: ChunkSectionLayer): UberGpuBuffer<SectionMesh> {
        if (!isD3D12BackendActive()) return original.call(name, usage, size, alignment, staging)
        val buffer = if (usage == GpuBuffer.USAGE_VERTEX) {
            D3D12TerrainVertexBuffer(name, layer, size, alignment, staging, copyLock) { uploader ->
                (uploader as StagingUploaderGeometryAccessor).illusionGeometryEncoder()
            }
        } else original.call(name, usage, size, alignment, staging)
        val dispatcher = illusionGeometryDispatcher ?: TerrainGeometryAllocations.Dispatcher(copyLock)
            .also { illusionGeometryDispatcher = it }
        dispatcher.attachBuffer(layer, buffer)
        return buffer
    }

    override val terrainGeometryDispatcher get() = illusionGeometryDispatcher

    override fun releaseTerrainView(releaseSections: Runnable) {
        copyLock.withLock {
            awaitTerrainRecording()
            checkNotNull(illusionGeometryDispatcher).releaseView(releaseSections)
        }
    }

    @Unique private fun awaitTerrainRecording() {
        while (d3d12Uploading) {
            check(!RenderSystem.isOnRenderThread()) { "Cannot retire terrain during upload" }
            val finished = d3d12UploadFinished ?: copyLock.newCondition().also { d3d12UploadFinished = it }
            // Recording temporarily unlocks copyLock. Staging handles must survive until publication.
            finished.awaitUninterruptibly()
        }
    }
}
