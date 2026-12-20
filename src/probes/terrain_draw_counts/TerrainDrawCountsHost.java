package probe;

import java.nio.ByteBuffer;
import net.minecraft.client.renderer.DynamicGpuData.IndexedDraw;

public final class TerrainDrawCountsHost {
    private enum Layer { SOLID, TRANSLUCENT }

    public static void main(String[] args) {
        var mesh = new Object();
        TerrainDrawCounts.begin(true);
        TerrainDrawCounts.select(mesh, Layer.SOLID);
        TerrainDrawCounts.accept(Layer.SOLID);
        TerrainDrawCounts.select(mesh, Layer.TRANSLUCENT);
        var draw = new IndexedDraw(6, 1, 0, 4, 2);
        var commands = ByteBuffer.allocate(64);
        commands.position(16);
        draw.write(commands);
        TerrainDrawCounts.end(true);
        if (commands.position() != 36) throw new AssertionError("Vanilla command size");

        TerrainDrawCounts.begin(true);
        TerrainDrawCounts.select(mesh, Layer.SOLID);
        TerrainDrawCounts.accept(Layer.SOLID);
        var duplicate = new IndexedDraw(6, 1, 0, 4, 2);
        TerrainDrawCounts.select(mesh, Layer.TRANSLUCENT);
        duplicate.write(commands);
        TerrainDrawCounts.end(true);

        TerrainDrawCounts.begin(true);
        TerrainDrawCounts.select(mesh, Layer.SOLID);
        TerrainDrawCounts.accept(Layer.TRANSLUCENT);
        commands.clear();
        duplicate.write(commands);
        TerrainDrawCounts.end(true);

        TerrainDrawCounts.begin(true);
        TerrainDrawCounts.residentCaptured(true, mesh, Layer.SOLID);
        TerrainDrawCounts.residentCaptured(true, mesh, Layer.SOLID);
        TerrainDrawCounts.residentAccepted(Layer.SOLID, 1);
        TerrainDrawCounts.residentAccepted(Layer.SOLID, 0);
        TerrainDrawCounts.end(true);

        TerrainDrawCounts.begin(true);
        TerrainDrawCounts.residentCaptured(true, mesh, Layer.SOLID);
        TerrainDrawCounts.residentCaptured(false, mesh, Layer.TRANSLUCENT);
        TerrainDrawCounts.residentAccepted(Layer.SOLID, 1);
        TerrainDrawCounts.select(mesh, Layer.SOLID);
        var residentDuplicate = new IndexedDraw(6, 1, 0, 4, 2);
        TerrainDrawCounts.select(mesh, Layer.TRANSLUCENT);
        var fallback = new IndexedDraw(6, 1, 0, 4, 2);
        TerrainDrawCounts.select(new Object(), Layer.SOLID);
        var otherMesh = new IndexedDraw(6, 1, 0, 4, 2);
        commands.clear();
        residentDuplicate.write(commands);
        fallback.write(commands);
        otherMesh.write(commands);
        TerrainDrawCounts.end(true);
    }
}
