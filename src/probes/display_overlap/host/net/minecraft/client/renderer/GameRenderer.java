package net.minecraft.client.renderer;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.renderpearl.api.GpuFormat;

public final class GameRenderer {
    private final RenderTarget target = new RenderTarget("Cancellation probe", GpuFormat.RGBA8_UNORM, null) {};

    public RenderTarget mainRenderTarget() {
        return target;
    }
}
