package io.github.dxegp.fixture;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import io.github.dxegp.render.terrain.mesh.D3D12SectionGeometryOwner;
import io.github.dxegp.render.terrain.mesh.D3D12TerrainSource;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.oit.OitStage;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.AddSectionGeometryEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import net.neoforged.neoforge.client.event.SubmitCustomGeometryEvent;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.EnumSet;

@EventBusSubscriber(value = Dist.CLIENT, modid = "dxr_mc")
public final class TerrainCompatibilityProbe {
    private static final Logger LOGGER = LoggerFactory.getLogger("terrain-compat");
    private static final int FRAME_LIMIT = 12;
    private static final int QUAD_INDEX_COUNT = 6;
    private static final int QUAD_VERTEX_COUNT = 4;
    private static final int MIXED_TICK_LIMIT = 400;
    private static final ChunkSectionLayer[] MIXED_LAYERS = {ChunkSectionLayer.SOLID, ChunkSectionLayer.TRANSLUCENT};
    private static final EnumSet<ChunkSectionLayer> mixedLayers = EnumSet.noneOf(ChunkSectionLayer.class);
    private static int worldTicks;
    private static int completed;
    private static int geometryBuilt;
    private static int directDraws;
    private static Stage expected = Stage.SUBMIT;
    private static GpuBuffer opaque;
    private static GpuBuffer translucent;

    private enum Stage {
        SUBMIT, OPAQUE, DEPTH_BOUNDS, TRANSMITTANCE, ACCUMULATE
    }

    @SubscribeEvent
    public static void appendGeometry(AddSectionGeometryEvent event) {
        BlockPos origin = event.getSectionOrigin();
        if (origin.getY() < 48 || origin.getY() > 96) return;
        var cursor = new BlockPos.MutableBlockPos();
        boolean grass = false;
        boolean water = false;
        for (int y = 0; y < 16 && !(grass && water); y++) {
            for (int z = 0; z < 16 && !(grass && water); z++) {
                for (int x = 0; x < 16; x++) {
                    var state = event.getLevel().getBlockState(cursor.setWithOffset(origin, x, y, z));
                    grass |= state.is(Blocks.GRASS_BLOCK);
                    water |= state.is(Blocks.WATER);
                }
            }
        }
        if (!grass && !water) return;
        boolean addSolid = grass;
        boolean addTranslucent = water;
        event.addRenderer(context -> {
            if (addSolid) appendQuad(context.getOrCreateChunkBuffer(ChunkSectionLayer.SOLID));
            if (addTranslucent) appendQuad(context.getOrCreateChunkBuffer(ChunkSectionLayer.TRANSLUCENT));
        });
    }

    private static void appendQuad(VertexConsumer output) {
        output.addVertex(1, 15, 1).setColor(255, 240, 50, 144).setUv(0, 0).setLight(15728880);
        output.addVertex(1, 15, 2).setColor(255, 240, 50, 144).setUv(0, 1).setLight(15728880);
        output.addVertex(2, 15, 2).setColor(255, 240, 50, 144).setUv(1, 1).setLight(15728880);
        output.addVertex(2, 15, 1).setColor(255, 240, 50, 144).setUv(1, 0).setLight(15728880);
    }

    @SubscribeEvent
    public static void submit(SubmitCustomGeometryEvent event) {
        if (completed == FRAME_LIMIT) return;
        record(Stage.SUBMIT);
        if (opaque == null) {
            var device = RenderSystem.getDevice();
            opaque = device.createBuffer(() -> "RenderPearl check opaque quad", GpuBuffer.USAGE_VERTEX,
                quad(-0.45f, 255, 225, 32, 255));
            translucent = device.createBuffer(() -> "RenderPearl check translucent quad", GpuBuffer.USAGE_VERTEX,
                quad(0.45f, 32, 220, 255, 144));
            RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS).getBuffer(QUAD_INDEX_COUNT);
        }
        LevelRenderState level = event.getLevelRenderState();
        var orientation = new Matrix4f(level.cameraRenderState.viewRotationMatrix).invert();
        event.getSubmitNodeCollector().submitCustomGeometry(new PoseStack(), RenderTypes.debugQuads(), (pose, vertices) -> {
            var point = new Vector3f();
            for (int corner = 0; corner < 4; corner++) {
                float x = corner == 0 || corner == 3 ? -0.18f : 0.18f;
                float y = corner < 2 ? -0.18f : 0.18f;
                orientation.transformPosition(point.set(x, y, -3f));
                vertices.addVertex(pose, point).setColor(235, 38, 195, 200);
            }
            geometryBuilt++;
        });
        expected = Stage.OPAQUE;
    }

    @SubscribeEvent
    public static void opaque(RenderLevelStageEvent.AfterOpaqueBlocks event) {
        checkMixedLayers(event);
        if (completed == FRAME_LIMIT) return;
        record(Stage.OPAQUE);
        draw(event.getRenderPass(), RenderPipelines.DEBUG_QUADS, opaque);
        expected = Stage.DEPTH_BOUNDS;
    }

    private static void checkMixedLayers(RenderLevelStageEvent.AfterOpaqueBlocks event) {
        if (mixedLayers.size() == MIXED_LAYERS.length) return;
        for (var candidate : event.getRenderableSections()) {
            if (!(candidate instanceof SectionRenderDispatcher.RenderSection section)) continue;
            var mesh = section.getSectionMesh();
            if (!(mesh instanceof D3D12SectionGeometryOwner owner)) continue;
            var geometry = owner.getD3d12Geometry();
            if (geometry == null) continue;
            for (var layer : MIXED_LAYERS) {
                if (mixedLayers.contains(layer)) continue;
                var upload = geometry.snapshot(layer);
                if (upload == null || upload.getSources() == null) continue;
                var source = upload.getSources();
                var vanilla = layer == ChunkSectionLayer.SOLID ? D3D12TerrainSource.BLOCK_MODEL : D3D12TerrainSource.FLUID;
                boolean sawVanilla = false;
                int extraVertices = 0;
                var ranges = source.ranges().iterator();
                while (ranges.hasNext()) {
                    var range = ranges.next();
                    sawVanilla |= range.getSource() == vanilla;
                    if (range.getSource() == D3D12TerrainSource.NEOFORGE_ADDITIONAL) {
                        extraVertices += range.getEndVertex() - range.getFirstVertex();
                    }
                }
                if (!sawVanilla || extraVertices == 0) continue;

                int expectedIndices = source.getVertexCount() / QUAD_VERTEX_COUNT * QUAD_INDEX_COUNT;
                var draw = mesh.getSectionDraw(layer);
                if (extraVertices != QUAD_VERTEX_COUNT || draw == null || draw.indexCount() != expectedIndices ||
                        upload.getIndexCount() != expectedIndices) {
                    throw new IllegalStateException("Mixed section " + section.getRenderOrigin() + " layer " + layer +
                        ": extra vertices=" + extraVertices + ", source-derived indices=" + expectedIndices +
                        ", vanilla draw=" + draw + ", packed indices=" + upload.getIndexCount());
                }
                mixedLayers.add(layer);
                LOGGER.info("Mixed section {} {} ({} vertices, {} extra)",
                    section.getRenderOrigin(), layer, source.getVertexCount(), extraVertices);
            }
        }
    }

    @SubscribeEvent
    public static void translucent(RenderLevelStageEvent.OitTranslucent event) {
        if (completed == FRAME_LIMIT) return;
        OitStage stage = event.getOitStage();
        record(Stage.valueOf(stage.name()));
        draw(event.getRenderPass(), RenderPipelines.OIT_DEBUG_QUADS.getPipeline(stage), translucent);
        expected = switch (stage) {
            case DEPTH_BOUNDS -> Stage.TRANSMITTANCE;
            case TRANSMITTANCE -> Stage.ACCUMULATE;
            case ACCUMULATE -> Stage.SUBMIT;
        };
        if (stage == OitStage.ACCUMULATE) {
            completed++;
            if (geometryBuilt != completed) {
                throw new IllegalStateException("Custom geometry built " + geometryBuilt + " times for " + completed + " frames");
            }
        }
    }

    @SubscribeEvent
    public static void close(ClientTickEvent.Post event) {
        if (opaque == null) return;
        if (completed != FRAME_LIMIT || mixedLayers.size() != MIXED_LAYERS.length) {
            if (++worldTicks == MIXED_TICK_LIMIT) {
                throw new IllegalStateException("Terrain compatibility timed out after " + completed +
                    " callback frames with mixed layers " + mixedLayers);
            }
            return;
        }
        opaque.close();
        translucent.close();
        opaque = null;
        translucent = null;
        LOGGER.info("Terrain compatibility passed ({} frames, {} custom, {} direct)",
            completed, geometryBuilt, directDraws);
        Minecraft.getInstance().stop();
    }

    private static void record(Stage stage) {
        if (expected != stage) {
            throw new IllegalStateException("Frame " + completed + " expected " + expected + ", received " + stage);
        }
        LOGGER.info("Frame {} stage {}", completed, stage);
    }

    private static void draw(RenderPass pass, RenderPipeline pipeline, GpuBuffer vertices) {
        var sequence = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS);
        pass.setPipeline(RenderSystem.getCompiledPipeline(pipeline));
        pass.setUniform("DynamicTransforms", RenderSystem.getDynamicUniforms().writeTransform(new Matrix4f()));
        pass.setVertexBuffer(0, vertices.slice());
        pass.setIndexBuffer(sequence.getBuffer(QUAD_INDEX_COUNT), sequence.type());
        pass.drawIndexed(QUAD_INDEX_COUNT, 1, 0, 0, 0);
        directDraws++;
    }

    private static ByteBuffer quad(float center, int red, int green, int blue, int alpha) {
        ByteBuffer vertices = ByteBuffer.allocateDirect(4 * 16).order(ByteOrder.nativeOrder());
        for (int corner = 0; corner < 4; corner++) {
            float x = corner == 0 || corner == 3 ? center - 0.18f : center + 0.18f;
            float y = corner < 2 ? -0.18f : 0.18f;
            vertices.putFloat(x).putFloat(y).putFloat(-3f);
            vertices.put((byte) red).put((byte) green).put((byte) blue).put((byte) alpha);
        }
        return vertices.flip();
    }
}
