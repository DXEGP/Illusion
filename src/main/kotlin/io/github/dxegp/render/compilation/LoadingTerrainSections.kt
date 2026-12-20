package io.github.dxegp.render.compilation

import net.minecraft.client.renderer.state.GameRenderState

interface LoadingTerrainSections {
    fun advanceLoadingTerrain(state: GameRenderState)
}
