package io.github.dxegp.d3d12.device

import com.mojang.blaze3d.systems.RenderSystem
import io.github.dxegp.mixin.backend.FrontendGpuDeviceBackendAccessor

fun isD3D12BackendActive(): Boolean =
    (RenderSystem.tryGetDevice() as? FrontendGpuDeviceBackendAccessor)?.illusionBackend() is D3D12Device
