package com.mojang.blaze3d.systems;

import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.backend.api.GpuDeviceBackend;
import java.lang.reflect.Proxy;

public final class RenderSystem {
    private static final Thread RENDER_THREAD = Thread.currentThread();
    private static GpuDevice device;

    public static void install(GpuDeviceBackend backend) {
        device = (GpuDevice) Proxy.newProxyInstance(
            GpuDevice.class.getClassLoader(), new Class<?>[] {GpuDevice.class},
            (proxy, method, arguments) -> {
                if (!method.getName().equals("createCommandEncoder")) {
                    throw new AssertionError("Unexpected device call " + method.getName());
                }
                backend.createCommandEncoder();
                return null;
            });
    }

    public static GpuDevice getDevice() {
        assertOnRenderThread();
        return device;
    }

    public static void assertOnRenderThread() {
        if (!isOnRenderThread()) {
            throw new AssertionError("Probe called outside the render thread");
        }
    }

    public static boolean isOnRenderThread() {
        return Thread.currentThread() == RENDER_THREAD;
    }
}
