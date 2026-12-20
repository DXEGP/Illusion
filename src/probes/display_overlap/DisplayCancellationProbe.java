import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.device.GpuSurface;
import com.mojang.renderpearl.api.device.SurfaceException;
import com.mojang.renderpearl.api.textures.GpuTexture;
import io.github.dxegp.d3d12.command.D3D12CommandEncoderBackend;
import io.github.dxegp.d3d12.device.D3D12Device;
import io.github.dxegp.d3d12.device.D3D12SubmissionMode;
import io.github.dxegp.d3d12.ffi.DisplayFrameSettlement;
import io.github.dxegp.d3d12.ffi.DisplaySubmissionState;
import io.github.dxegp.d3d12.ffi.MCDR_ABI;
import io.github.dxegp.d3d12.resource.D3D12GpuTexture;
import io.github.dxegp.d3d12.resource.D3D12GpuTextureView;
import io.github.dxegp.d3d12.shader.D3D12PipelineCompiler;
import io.github.dxegp.d3d12.surface.D3D12GpuSurface;
import io.github.dxegp.render.frame.vanilla.VanillaCommandRecordingFactory;
import io.github.dxegp.render.frame.vanilla.VanillaFrameCoordinator;
import com.mojang.renderpearl.api.commands.GpuFence;
import java.lang.reflect.Proxy;
import net.minecraft.client.renderer.state.GameRenderState;

public final class DisplayCancellationProbe {
    public static void main(String[] args) throws Exception {
        var compiler = (D3D12PipelineCompiler) Proxy.newProxyInstance(
            D3D12PipelineCompiler.class.getClassLoader(),
            new Class<?>[] {D3D12PipelineCompiler.class},
            (proxy, method, arguments) -> {
                if (method.getName().equals("close")) return null;
                throw new AssertionError("Unexpected pipeline call " + method.getName());
            });
        var mode = D3D12SubmissionMode.valueOf(args[0]);
        var backend = new D3D12Device(VanillaCommandRecordingFactory.INSTANCE, compiler, mode);
        RenderSystem.install(backend);
        try (AutoCloseable deviceLifetime = backend::close) {
            var coordinator = VanillaFrameCoordinator.INSTANCE;
            var state = new GameRenderState();
            state.shouldRenderLevel = true;
            if (mode == D3D12SubmissionMode.ASYNCHRONOUS) {
                verifyAsyncSkippedPresent(coordinator, state, backend);
            } else {
                verifySynchronousCancellation(coordinator, state, backend);
            }
        }
        System.out.println("PASS " + mode + " display cancellation and next frame");
    }

    private static void verifySynchronousCancellation(VanillaFrameCoordinator coordinator,
        GameRenderState state, D3D12Device backend) {
        coordinator.beginDisplayFrame$io_github_dxegp_dxr_mc(state);
        coordinator.retireUnpresentedFrame$io_github_dxegp_dxr_mc();
        coordinator.beginDisplayFrame$io_github_dxegp_dxr_mc(state);
        var encoder = (D3D12CommandEncoderBackend) backend.createCommandEncoder();
        var abi = MCDR_ABI.INSTANCE;
        long context = encoder.nativeHandle();
        encoder.submit();
        long displayFence = abi.D3D12GetFenceValue(context);
        var pending = abi.D3D12SettleDisplayFrameV1$io_github_dxegp_dxr_mc(context, 0);
        if (!(pending instanceof DisplayFrameSettlement.TimedOut timedOut)
            || timedOut.getReceipt().getSubmission() != DisplaySubmissionState.SUBMITTED
            || displayFence <= 0
            || timedOut.getReceipt().getCommandFenceValue() != displayFence) {
            throw new AssertionError("Display frame was not submitted: " + pending);
        }
        if (encoder.nativeHandle() != context) {
            throw new AssertionError("Follow-up commands changed command contexts");
        }
        try {
            coordinator.retireUnpresentedFrame$io_github_dxegp_dxr_mc();
        } finally {
            long commandFence = abi.D3D12GetFenceValue(context);
            System.out.printf("display fence=%d, context fence=%d%n", displayFence, commandFence);
            if (commandFence <= displayFence) {
                throw new AssertionError("Cancellation did not advance the context fence");
            }
        }
        requireSettledDisplay(context);
        coordinator.beginDisplayFrame$io_github_dxegp_dxr_mc(state);
        coordinator.retireUnpresentedFrame$io_github_dxegp_dxr_mc();
    }

    private static void verifyAsyncSkippedPresent(VanillaFrameCoordinator coordinator,
        GameRenderState state, D3D12Device backend) throws Exception {
        var abi = MCDR_ABI.INSTANCE;
        long window = abi.D3D12CreateHiddenWindow(64, 64);
        if (window == 0) throw new AssertionError("Hidden window creation failed");
        var configuration = new GpuSurface.Configuration(64, 64, GpuSurface.PresentMode.IMMEDIATE);
        try (var active = new D3D12GpuSurface(window);
             var unavailable = new D3D12GpuSurface(window);
             var texture = new D3D12GpuTexture(GpuTexture.USAGE_TEXTURE_BINDING
                 | GpuTexture.USAGE_RENDER_ATTACHMENT, "Cancellation probe", GpuFormat.RGBA8_UNORM, 64, 64, 1, 1);
             var view = new D3D12GpuTextureView(texture, 0, 1)) {
            active.configure(configuration);
            coordinator.beginDisplayFrame$io_github_dxegp_dxr_mc(state);
            var encoder = (D3D12CommandEncoderBackend) backend.createCommandEncoder();
            long context = encoder.nativeHandle();
            unavailable.acquireNextTexture();
            unavailable.blitFromTexture(encoder, view);
            encoder.submit();
            unavailable.present();
            requireSettledDisplay(context);
            try {
                unavailable.acquireNextTexture();
                throw new AssertionError("Unconfigured surface did not report deferred acquire failure");
            } catch (SurfaceException expected) {
                System.out.println("Confirmed deferred acquire failure: " + expected.getMessage());
            }
            coordinator.beginDisplayFrame$io_github_dxegp_dxr_mc(state);
            active.acquireNextTexture();
            active.blitFromTexture(encoder, view);
            long before = abi.D3D12GetFenceValue(context);
            encoder.submit();
            active.present();
            try (var first = encoder.pendingRingFence$io_github_dxegp_dxr_mc();
                 var second = encoder.pendingRingFence$io_github_dxegp_dxr_mc()) {
                if (first == null || second == null) throw new AssertionError("Ring rotation settled submission");
                if (!first.awaitCompletion(GpuFence.NO_TIMEOUT) || !second.awaitCompletion(0)
                    || abi.D3D12GetFenceValue(context) != before + 1
                    || encoder.pendingRingFence$io_github_dxegp_dxr_mc() != null) {
                    throw new AssertionError("Ring slots did not share the submitted fence");
                }
            }
            coordinator.closeDisplayFrames$io_github_dxegp_dxr_mc();
            requireSettledDisplay(context);
        } finally {
            abi.D3D12DestroyHiddenWindow(window);
        }
    }

    private static void requireSettledDisplay(long context) {
        if (MCDR_ABI.INSTANCE.D3D12SettleDisplayFrameV1$io_github_dxegp_dxr_mc(context, 0)
            != DisplayFrameSettlement.Empty.INSTANCE) {
            throw new AssertionError("Display receipt was not consumed");
        }
    }
}
