package io.github.dxegp.fixture;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.oit.OitPipelineSet;
import net.minecraft.client.renderer.oit.OitStage;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import org.joml.Matrix4f;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.atomic.AtomicInteger;

@EventBusSubscriber(value = Dist.CLIENT, modid = "dxr_mc")
public final class OitReadbackProbe {
    private static final int[][] EXPECTED = {
        {128, 0, 64}, {128, 0, 64}, {96, 0, 96}, {255, 0, 0}, {128, 0, 0}, {0, 0, 0}
    };
    private static final AtomicInteger completed = new AtomicInteger();
    private static final GpuBuffer[] geometry = new GpuBuffer[5];
    private static int frame;
    private static int stages;
    private static int ticks;
    private static int worldTicks;
    private static volatile AssertionError mismatch;
    private static RenderPipeline backdrop;
    private static OitPipelineSet light;

    private static GpuBuffer quad(float distance, int rgba) {
        ByteBuffer vertices = ByteBuffer.allocateDirect(64).order(ByteOrder.nativeOrder());
        for (int corner = 0; corner < 4; corner++) {
            vertices.putFloat(corner == 0 || corner == 3 ? -0.2f : 0.2f);
            vertices.putFloat(corner < 2 ? -0.2f : 0.2f).putFloat(-distance);
            vertices.putInt(Integer.reverseBytes(rgba));
        }
        return RenderSystem.getDevice().createBuffer(() -> "OIT test quad", GpuBuffer.USAGE_VERTEX, vertices.flip());
    }

    @SubscribeEvent
    public static void opaque(RenderLevelStageEvent.AfterOpaqueBlocks event) {
        if (frame == EXPECTED.length || worldTicks < 60) return;
        if (backdrop == null) {
            backdrop = RenderPipelines.DEBUG_QUADS.toBuilder().withLocation("probe/opaque")
                .withDepthStencilState(DepthStencilState.DEFAULT).build();
            light = OitPipelineSet.builder("probe_light", RenderPipeline.builder(RenderPipelines.OIT_DEBUG_FILLED_SNIPPET)
                .withShaderDefine("OIT_ADDITIVE")).build();
            geometry[0] = quad(0.6f, 0x000000ff);
            geometry[1] = quad(0.2f, 0xff000080);
            geometry[2] = quad(0.4f, 0x0000ff80);
            geometry[3] = quad(0.2f, 0x0000ff80);
            geometry[4] = quad(0.2f, 0xff0000ff);
        }
        draw(event.getRenderPass(), backdrop, geometry[0]);
    }

    @SubscribeEvent
    public static void translucent(RenderLevelStageEvent.OitTranslucent event) {
        if (frame == EXPECTED.length || backdrop == null) return;
        OitStage stage = event.getOitStage();
        if (stage.ordinal() != stages++) throw new AssertionError("Unexpected stage " + stage);
        RenderPass pass = event.getRenderPass();
        RenderPipeline pipeline = RenderPipelines.OIT_DEBUG_QUADS.getPipeline(stage);
        if (frame == 4) {
            draw(pass, light.getPipeline(stage), geometry[1]);
        } else if (frame < 4) {
            draw(pass, pipeline, geometry[frame == 1 ? 2 : frame == 3 ? 4 : 1]);
            draw(pass, pipeline, geometry[frame == 1 ? 1 : frame == 2 ? 3 : 2]);
        }
    }

    private static void draw(RenderPass pass, RenderPipeline pipeline, GpuBuffer vertices) {
        var indices = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS);
        pass.setPipeline(RenderSystem.getCompiledPipeline(pipeline));
        pass.setUniform("DynamicTransforms", RenderSystem.getDynamicUniforms().writeTransform(new Matrix4f()));
        pass.setVertexBuffer(0, vertices.slice());
        pass.setIndexBuffer(indices.getBuffer(6), indices.type());
        pass.drawIndexed(6, 1, 0, 0, 0);
    }

    @SubscribeEvent
    public static void read(RenderLevelStageEvent.AfterLevel event) {
        if (frame == EXPECTED.length || backdrop == null) return;
        if (stages != 3) throw new AssertionError("Expected three stages, got " + stages);
        stages = 0;
        int sample = frame++;
        var target = Minecraft.getInstance().gameRenderer.mainRenderTarget();
        var device = RenderSystem.getDevice();
        var result = device.createBuffer(() -> "OIT pixel", GpuBuffer.USAGE_COPY_DST | GpuBuffer.USAGE_MAP_READ, 256L);
        device.createCommandEncoder().copyTextureToBuffer(target.getColorTexture(), result, 0L, () -> {
            try (result; var mapped = result.map(true, false)) {
                var pixel = mapped.data();
                var rgb = new int[] {pixel.get(0) & 255, pixel.get(1) & 255, pixel.get(2) & 255};
                LoggerFactory.getLogger("oit-check").info("OIT sample {} RGB {}", sample, rgb);
                for (int channel = 0; channel < rgb.length; channel++) {
                    if (Math.abs(rgb[channel] - EXPECTED[sample][channel]) > 2)
                        mismatch = new AssertionError("Unexpected OIT pixel at sample " + sample);
                }
                completed.incrementAndGet();
            }
        }, 0, target.width / 2, target.height / 2, 1, 1);
    }

    @SubscribeEvent
    public static void finish(ClientTickEvent.Post event) {
        if (Minecraft.getInstance().player != null) worldTicks++;
        if (completed.get() == EXPECTED.length) {
            for (var buffer : geometry) buffer.close();
            if (mismatch != null) throw mismatch;
            LoggerFactory.getLogger("oit-check").info("OIT readback passed");
            Minecraft.getInstance().stop();
        } else if (++ticks > 1200) {
            throw new AssertionError("Missing OIT samples");
        }
    }
}
