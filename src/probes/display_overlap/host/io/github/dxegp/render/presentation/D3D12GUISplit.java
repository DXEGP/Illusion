package io.github.dxegp.render.presentation;

import org.joml.Vector4fc;
import io.github.dxegp.d3d12.resource.D3D12GpuTexture;

public final class D3D12GUISplit {
    public static final D3D12GUISplit INSTANCE = new D3D12GUISplit();

    public void beginFrame$io_github_dxegp_dxr_mc(Vector4fc clearColor) {}

    public static void discardFrame() {}

    public static D3D12GpuTexture presentSourceTexture(D3D12GpuTexture fallback) {
        return fallback;
    }
}
