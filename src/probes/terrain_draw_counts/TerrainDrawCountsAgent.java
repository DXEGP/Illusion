package probe;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.nio.file.Path;
import java.security.ProtectionDomain;
import java.util.jar.JarFile;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.commons.AdviceAdapter;

public final class TerrainDrawCountsAgent {
    private static final String LEVEL = "net/minecraft/client/renderer/LevelRenderer";
    private static final String INDEXED = "net/minecraft/client/renderer/DynamicGpuData$IndexedDraw";
    private static final String TERRAIN_MESH = "io/github/dxegp/render/terrain/mesh/";
    private static final String EXTRACTION = TERRAIN_MESH + "D3D12MeshDrawCapture$Extraction";
    private static final String RESIDENT_BATCH = TERRAIN_MESH + "D3D12MeshDrawCapture$ResidentBatch";
    private static final String REGIONS = TERRAIN_MESH + "D3D12TerrainRegionPage";
    private static final String DISPATCHER = TERRAIN_MESH + "TerrainGeometryAllocations$Dispatcher";
    private static final String COUNTS = "probe/TerrainDrawCounts";
    private static final String LAYER = "Lnet/minecraft/client/renderer/chunk/ChunkSectionLayer;";
    private static final String MESH = "Lnet/minecraft/client/renderer/chunk/SectionMesh;";

    public static void premain(String directory, Instrumentation instrumentation) throws Exception {
        var path = Path.of(directory);
        instrumentation.appendToBootstrapClassLoaderSearch(new JarFile(path.resolve("marks.jar").toFile()));
        Runtime.getRuntime().addShutdownHook(new Thread(() ->
            TerrainDrawCounts.finish(path.resolve("terrain-draw-counts.csv")), "terrain-draw-counts"));
        instrumentation.addTransformer(new ClassFileTransformer() {
            @Override
            public byte[] transform(Module module, ClassLoader loader, String owner, Class<?> redefining,
                    ProtectionDomain domain, byte[] bytecode) {
                if (!LEVEL.equals(owner) && !INDEXED.equals(owner) && !EXTRACTION.equals(owner) &&
                    !RESIDENT_BATCH.equals(owner) && !DISPATCHER.equals(owner)) return null;
                return instrument(owner, bytecode);
            }
        });
    }

    private static byte[] instrument(String owner, byte[] bytecode) {
        var reader = new ClassReader(bytecode);
        var writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                    String[] exceptions) {
                var visitor = super.visitMethod(access, name, descriptor, signature, exceptions);
                var arguments = Type.getArgumentTypes(descriptor);
                boolean prepare = owner.equals(LEVEL) &&
                    (name.equals("prepareChunkRenders") || name.equals("prepareChunkRendersIndirect"));
                boolean select = owner.equals(LEVEL) && name.contains("D3D12SelectTerrain") &&
                    arguments.length > 2 && arguments[1].getDescriptor().equals(MESH) &&
                    arguments[2].getDescriptor().equals(LAYER);
                boolean accept = owner.equals(EXTRACTION) && name.equals("add") && descriptor.startsWith("(" + LAYER);
                boolean residentCapture = owner.equals(DISPATCHER) && name.startsWith("captureResident") &&
                    descriptor.startsWith("(" + MESH + LAYER) && descriptor.endsWith(")Z");
                boolean residentAdd = owner.equals(RESIDENT_BATCH) && name.equals("add") &&
                    descriptor.equals("(L" + TERRAIN_MESH + "TerrainGeometryAllocations$Allocation;F)Z");
                boolean indexed = owner.equals(INDEXED) && name.equals("<init>") && descriptor.equals("(IIIII)V");
                boolean write = owner.equals(INDEXED) && name.equals("write") && descriptor.equals("(Ljava/nio/ByteBuffer;)V");
                if (!prepare && !select && !accept && !residentCapture && !residentAdd && !indexed && !write) return visitor;

                return new AdviceAdapter(Opcodes.ASM9, visitor, access, name, descriptor) {
                    private int initialPosition;
                    private int initialDrawCount;

                    @Override
                    protected void onMethodEnter() {
                        if (prepare) {
                            push(name.equals("prepareChunkRendersIndirect"));
                            visitMethodInsn(INVOKESTATIC, COUNTS, "begin", "(Z)V", false);
                        } else if (select) {
                            loadArg(1);
                            loadArg(2);
                            visitMethodInsn(INVOKESTATIC, COUNTS, "select", "(Ljava/lang/Object;Ljava/lang/Enum;)V", false);
                        } else if (residentAdd) {
                            loadThis();
                            visitMethodInsn(INVOKEVIRTUAL, RESIDENT_BATCH, "getDrawCount", "()I", false);
                            initialDrawCount = newLocal(Type.INT_TYPE);
                            storeLocal(initialDrawCount);
                        } else if (write) {
                            loadArg(0);
                            visitMethodInsn(INVOKEVIRTUAL, "java/nio/ByteBuffer", "position", "()I", false);
                            initialPosition = newLocal(Type.INT_TYPE);
                            storeLocal(initialPosition);
                        }
                    }

                    @Override
                    protected void onMethodExit(int opcode) {
                        if (prepare) {
                            push(opcode == ARETURN);
                            visitMethodInsn(INVOKESTATIC, COUNTS, "end", "(Z)V", false);
                        } else if (opcode == RETURN && accept) {
                            loadArg(0);
                            visitMethodInsn(INVOKESTATIC, COUNTS, "accept", "(Ljava/lang/Enum;)V", false);
                        } else if (opcode == IRETURN && residentCapture) {
                            dup();
                            loadArg(0);
                            loadArg(1);
                            visitMethodInsn(INVOKESTATIC, COUNTS, "residentCaptured", "(ZLjava/lang/Object;Ljava/lang/Enum;)V", false);
                        } else if (opcode == IRETURN && residentAdd) {
                            loadThis();
                            visitMethodInsn(INVOKEVIRTUAL, RESIDENT_BATCH, "getPage", "()L" + REGIONS + ";", false);
                            visitMethodInsn(INVOKEVIRTUAL, REGIONS, "getLayer", "()" + LAYER, false);
                            loadThis();
                            visitMethodInsn(INVOKEVIRTUAL, RESIDENT_BATCH, "getDrawCount", "()I", false);
                            loadLocal(initialDrawCount);
                            math(SUB, Type.INT_TYPE);
                            visitMethodInsn(INVOKESTATIC, COUNTS, "residentAccepted", "(Ljava/lang/Enum;I)V", false);
                        } else if (opcode == RETURN && indexed) {
                            loadThis();
                            visitMethodInsn(INVOKESTATIC, COUNTS, "indexed", "(Ljava/lang/Object;)V", false);
                        } else if (opcode == RETURN && write) {
                            loadThis();
                            loadArg(0);
                            visitMethodInsn(INVOKEVIRTUAL, "java/nio/ByteBuffer", "position", "()I", false);
                            loadLocal(initialPosition);
                            math(SUB, Type.INT_TYPE);
                            visitMethodInsn(INVOKESTATIC, COUNTS, "written", "(Ljava/lang/Object;I)V", false);
                        }
                    }
                };
            }
        }, ClassReader.EXPAND_FRAMES);
        return writer.toByteArray();
    }
}
