package probe;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;

public final class TerrainDrawCounts {
    private static final ThreadLocal<Extraction> current = new ThreadLocal<>();
    private static final ArrayList<String> rows = new ArrayList<>();

    private static final class Counts {
        int accepted;
        int indexed;
        int acceptedIndexed;
        long bytes;
        long acceptedBytes;
    }

    private record Selection(Counts counts, boolean accepted) {}

    private static final class Extraction {
        final boolean indirect;
        final LinkedHashMap<String, Counts> layers = new LinkedHashMap<>();
        final IdentityHashMap<Object, Selection> draws = new IdentityHashMap<>();
        final IdentityHashMap<Object, Integer> residentLayers = new IdentityHashMap<>();
        Counts layer;
        boolean accepted;

        Extraction(boolean indirect) {
            this.indirect = indirect;
        }
    }

    public static void begin(boolean indirect) {
        current.set(new Extraction(indirect));
    }

    public static void select(Object mesh, Enum<?> layer) {
        var extraction = current.get();
        if (extraction == null) return;
        extraction.layer = extraction.layers.computeIfAbsent(layer.name(), name -> new Counts());
        extraction.accepted = (extraction.residentLayers.getOrDefault(mesh, 0) & (1 << layer.ordinal())) != 0;
    }

    public static void residentCaptured(boolean accepted, Object mesh, Enum<?> layer) {
        if (!accepted) return;
        var extraction = current.get();
        if (extraction == null) return;
        int layers = extraction.residentLayers.getOrDefault(mesh, 0);
        extraction.residentLayers.put(mesh, layers | (1 << layer.ordinal()));
    }

    public static void residentAccepted(Enum<?> layer, int added) {
        if (added == 0) return;
        var extraction = current.get();
        if (extraction == null) return;
        extraction.layers.computeIfAbsent(layer.name(), name -> new Counts()).accepted += added;
    }

    public static void accept(Enum<?> layer) {
        var extraction = current.get();
        if (extraction == null) return;
        var counts = extraction.layers.get(layer.name());
        if (counts == null || counts != extraction.layer) {
            extraction.layers.computeIfAbsent("UNATTRIBUTED", name -> new Counts()).accepted++;
            return;
        }
        extraction.accepted = true;
        counts.accepted++;
    }

    public static void indexed(Object draw) {
        var extraction = current.get();
        if (extraction == null) return;
        var layer = extraction.layer;
        if (layer == null) {
            layer = extraction.layers.computeIfAbsent("UNATTRIBUTED", name -> new Counts());
        }
        layer.indexed++;
        if (extraction.accepted) layer.acceptedIndexed++;
        if (extraction.indirect) extraction.draws.put(draw, new Selection(layer, extraction.accepted));
    }

    public static void written(Object draw, int bytes) {
        var extraction = current.get();
        if (extraction == null) return;
        var selection = extraction.draws.get(draw);
        if (selection == null) {
            extraction.layers.computeIfAbsent("UNATTRIBUTED", name -> new Counts()).bytes += bytes;
            return;
        }
        selection.counts.bytes += bytes;
        if (selection.accepted) selection.counts.acceptedBytes += bytes;
    }

    public static void end(boolean complete) {
        var extraction = current.get();
        current.remove();
        if (extraction == null || !complete || extraction.layers.isEmpty()) return;
        var time = Instant.now();
        synchronized (rows) {
            extraction.layers.forEach((layer, counts) -> rows.add(
                time + "," + extraction.indirect + "," + layer + "," + counts.accepted + "," +
                counts.indexed + "," + counts.bytes + "," + counts.acceptedIndexed + "," + counts.acceptedBytes));
        }
    }

    public static void finish(Path output) {
        synchronized (rows) {
            try (var writer = Files.newBufferedWriter(output)) {
                writer.write("utc,indirect,layer,accepted,indexed,bytes,acceptedIndexed,acceptedBytes\n");
                for (var row : rows) {
                    writer.write(row);
                    writer.newLine();
                }
            } catch (IOException error) {
                throw new IllegalStateException("Unable to write terrain draw counts", error);
            }
        }
    }
}
