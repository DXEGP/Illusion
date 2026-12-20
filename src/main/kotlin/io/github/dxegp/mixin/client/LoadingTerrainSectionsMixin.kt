package io.github.dxegp.mixin.client

import net.minecraft.client.renderer.LevelRenderer
import net.minecraft.client.renderer.SectionOcclusionGraph
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher
import net.minecraft.core.BlockPos
import net.minecraft.client.renderer.state.GameRenderState
import net.minecraft.client.renderer.state.level.CameraRenderState
import net.minecraft.util.Util
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.Shadow
import org.spongepowered.asm.mixin.gen.Invoker
import io.github.dxegp.render.compilation.LoadingTerrainSections
import io.github.dxegp.render.terrain.mesh.TerrainGeometryExtractionSource

@Mixin(LevelRenderer::class)
abstract class LoadingTerrainSectionsMixin : LoadingTerrainSections {
    @Shadow abstract fun sectionRenderDispatcher(): SectionRenderDispatcher?
    @Shadow abstract fun sectionOcclusionGraph(): SectionOcclusionGraph
    @Shadow abstract fun isSectionCompiledAndVisible(pos: BlockPos, fade: Long): Boolean
    @Invoker("repositionCamera") protected abstract fun D3D12RepositionCamera(camera: CameraRenderState)
    @Invoker("compileSections") protected abstract fun D3D12CompileSections(camera: CameraRenderState)

    override fun advanceLoadingTerrain(state: GameRenderState) {
        val level = state.levelRenderState
        val camera = level.cameraRenderState
        D3D12RepositionCamera(camera)
        D3D12CompileSections(camera)
        sectionRenderDispatcher()?.let { dispatcher ->
            val geometry = (dispatcher as? TerrainGeometryExtractionSource)?.terrainGeometryDispatcher
            if (geometry != null) {
                geometry.tryUploadLoading(dispatcher)
            } else {
                dispatcher.lock()
                try {
                    dispatcher.uploadTerrainBuffersToGpu()
                } finally {
                    dispatcher.unlock()
                }
            }
        }
        sectionOcclusionGraph().update(camera, state.optionsRenderState.fov, level.chunkLoadingRenderState)
        level.playerCompiledSectionCallback?.let { ready ->
            val fade = Util.toMillis(state.optionsRenderState.chunkSectionFadeInTime)
            if (isSectionCompiledAndVisible(camera.blockPos, fade)) ready.run()
        }
    }
}
