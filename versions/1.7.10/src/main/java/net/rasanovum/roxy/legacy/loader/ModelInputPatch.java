package net.rasanovum.roxy.legacy.loader;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/** Adapts the modern Minecraft model input and legacy face-lighting convention. */
final class ModelInputPatch implements Opcodes {

    private static final String BAKERY = "me/cortex/voxy/client/core/model/bakery/";
    private static final String MODEL = "me/cortex/voxy/client/core/model/";
    private static final String FACE_TEXTURES = "[L" + MODEL + "ColourDepthTextureData;";
    private static final String MESHER = "me/cortex/voxy/client/core/rendering/building/RenderDataFactory";
    private static final String BRIDGE = VoxyPlatformPatch.BRIDGE;

    private ModelInputPatch() {}

    static byte[] apply(String name, byte[] input) {
        if (name.equals(MESHER.replace('/', '.'))) return adaptBoundaryLighting(input);
        if (name.equals("me.cortex.voxy.client.core.model.ModelFactory")) return adaptLighting(input);
        if (name.equals((BAKERY + "SoftwareRasterizer").replace('/', '.'))) return adaptMaterialColour(input);
        if (!name.equals((BAKERY + "SoftwareModelTextureBakery").replace('/', '.'))
            && !name.equals((BAKERY + "ReuseVertexConsumer").replace('/', '.'))) return input;
        ClassReader reader = new ClassReader(input);
        ClassWriter writer = new ClassWriter(0);
        reader.accept(new ClassVisitor(ASM9, writer) {

            @Override
            public MethodVisitor visitMethod(int access, String method, String desc, String signature,
                String[] exceptions) {
                // Modern BakedQuad is replaced by captured GTNH quads; remove the unused input overload.
                if (name.endsWith("ReuseVertexConsumer") && method.equals("quad")) return null;
                if (method.equals("shouldReturnAirForFluid")) return null;
                MethodVisitor mv = super.visitMethod(access, method, desc, signature, exceptions);
                if (method.equals("setupTexture")) {
                    mv.visitCode();
                    mv.visitVarInsn(ALOAD, 0);
                    mv.visitFieldInsn(
                        GETFIELD,
                        BAKERY + "SoftwareModelTextureBakery",
                        "rasterizer",
                        "L" + BAKERY + "SoftwareRasterizer;");
                    mv.visitMethodInsn(
                        INVOKESTATIC,
                        BRIDGE + "GeometryHooks",
                        "setupTexture",
                        "(L" + BAKERY + "SoftwareRasterizer;)V",
                        false);
                    mv.visitInsn(RETURN);
                    mv.visitMaxs(1, 1);
                    mv.visitEnd();
                    return null;
                }
                if (method.equals("bakeBlockModel") || method.equals("bakeFluidState")) {
                    mv.visitCode();
                    mv.visitVarInsn(ALOAD, 0);
                    mv.visitFieldInsn(
                        GETFIELD,
                        BAKERY + "SoftwareModelTextureBakery",
                        "vc",
                        "L" + BAKERY + "ReuseVertexConsumer;");
                    mv.visitVarInsn(ALOAD, 1);
                    mv.visitVarInsn(ALOAD, 2);
                    if (method.equals("bakeFluidState")) mv.visitVarInsn(ILOAD, 3);
                    else mv.visitInsn(ICONST_M1);
                    mv.visitMethodInsn(
                        INVOKESTATIC,
                        BRIDGE + "GeometryHooks",
                        "append",
                        "(L" + BAKERY
                            + "ReuseVertexConsumer;L"
                            + BRIDGE
                            + "BlockState;L"
                            + BRIDGE
                            + "PlatformTypes$Layer;I)V",
                        false);
                    mv.visitInsn(RETURN);
                    mv.visitMaxs(4, method.equals("bakeFluidState") ? 4 : 3);
                    mv.visitEnd();
                    return null;
                }
                return mv;
            }
        }, 0);
        return writer.toByteArray();
    }

    private static byte[] adaptMaterialColour(byte[] input) {
        ClassWriter output = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        final int[] hooks = { 0 };
        new ClassReader(input).accept(new ClassVisitor(ASM9, output) {

            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String signature,
                String[] exceptions) {
                MethodVisitor method = super.visitMethod(access, name, desc, signature, exceptions);
                if (!name.equals("rasterPixel") || !desc.equals("(IFFF)V")) return method;
                return new MethodVisitor(ASM9, method) {

                    @Override
                    public void visitMethodInsn(int opcode, String owner, String name, String desc, boolean itf) {
                        super.visitMethodInsn(opcode, owner, name, desc, itf);
                        if (opcode == INVOKEVIRTUAL && owner.equals(BAKERY + "SoftwareRasterizer")
                            && name.equals("sampleTexture")
                            && desc.equals("(FF)I")) {
                            // The pinned rasterPixel has already decoded the quad's metadata into local 6.
                            super.visitVarInsn(ILOAD, 6);
                            super.visitMethodInsn(
                                INVOKESTATIC,
                                "net/rasanovum/roxy/legacy/bridge/LegacyVertexColour",
                                "applyMaterialTint",
                                "(II)I",
                                false);
                            hooks[0]++;
                        }
                    }
                };
            }
        }, 0);
        if (hooks[0] != 1) throw new IllegalStateException("Unsupported Voxy material texture lookup");
        return output.toByteArray();
    }

    private static byte[] adaptLighting(byte[] input) {
        ClassWriter output = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        final int[] lightingHooks = { 0 }, dedupHooks = { 0 };
        new ClassReader(input).accept(new ClassVisitor(ASM9, output) {

            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String signature,
                String[] exceptions) {
                MethodVisitor visitor = super.visitMethod(access, name, desc, signature, exceptions);
                String bakeResult = "(IL" + BRIDGE
                    + "BlockState;"
                    + FACE_TEXTURES
                    + "ZZL"
                    + BRIDGE
                    + "PlatformTypes$Layer;)L"
                    + MODEL
                    + "ModelFactory$ModelBakeResultUpload;";
                if (!name.equals("processTextureBakeResult") || !desc.equals(bakeResult)) return visitor;
                return new MethodVisitor(ASM9, visitor) {

                    private boolean modelMetadata;

                    @Override
                    public void visitMethodInsn(int opcode, String owner, String name, String desc, boolean itf) {
                        if (opcode == INVOKESPECIAL && owner.equals(MODEL + "ModelFactory$ModelEntry")
                            && name.equals("<init>")
                            && desc.equals("(" + FACE_TEXTURES + "II)V")) {
                            // The CPU-only key has room for a shade bit: fluid IDs are -1 or a 16-bit model ID.
                            // Pack the constructor argument only, leaving the fluid LUT and tint colour intact.
                            super.visitInsn(SWAP);
                            super.visitInsn(ICONST_1);
                            super.visitInsn(ISHL);
                            super.visitVarInsn(ILOAD, 4); // isShaded
                            super.visitInsn(IOR);
                            super.visitInsn(SWAP);
                            dedupHooks[0]++;
                        }
                        super.visitMethodInsn(opcode, owner, name, desc, itf);
                    }

                    @Override
                    public void visitFieldInsn(int opcode, String owner, String field, String descriptor) {
                        super.visitFieldInsn(opcode, owner, field, descriptor);
                        if (opcode == GETFIELD && field.equals("metadataCache") && descriptor.equals("[J"))
                            modelMetadata = true;
                    }

                    @Override
                    public void visitInsn(int opcode) {
                        if (opcode == LASTORE && modelMetadata) {
                            super.visitVarInsn(ALOAD, 2);
                            super.visitMethodInsn(
                                INVOKESTATIC,
                                BRIDGE + "GeometryHooks",
                                "adaptLighting",
                                "(JL" + BRIDGE + "BlockState;)J",
                                false);
                            modelMetadata = false;
                            lightingHooks[0]++;
                        }
                        super.visitInsn(opcode);
                    }
                };
            }
        }, 0);
        if (dedupHooks[0] != 1) throw new IllegalStateException("Unsupported Voxy model deduplication key");
        if (lightingHooks[0] != 1) throw new IllegalStateException("Unsupported Voxy model lighting boundary");
        return output.toByteArray();
    }

    private static byte[] adaptBoundaryLighting(byte[] input) {
        ClassWriter output = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        final int[] hooks = { 0 };
        new ClassReader(input).accept(new ClassVisitor(ASM9, output) {

            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String signature,
                String[] exceptions) {
                MethodVisitor method = super.visitMethod(access, name, desc, signature, exceptions);
                if (!name.equals("generateYZNonOpaqueOuterGeometry") || !desc.equals("(I)V")) return method;
                return new MethodVisitor(ASM9, method) {

                    @Override
                    public void visitMethodInsn(int opcode, String owner, String name, String desc, boolean itf) {
                        if (opcode == INVOKESTATIC && owner.equals(MESHER)
                            && name.equals("applyQuadLight")
                            && desc.equals("(JJ)J")) {
                            // At both face emissions, the stack holds the quad and its model metadata.
                            // These locals are the neighboring samples already fetched by the pinned mesher.
                            super.visitVarInsn(ILOAD, 1); // axis
                            super.visitVarInsn(ILOAD, 2); // section side
                            super.visitVarInsn(LLOAD, 14); // cross-section voxel
                            super.visitVarInsn(LLOAD, 21); // adjacent in-section quad
                            super.visitMethodInsn(
                                INVOKESTATIC,
                                BRIDGE + "GeometryHooks",
                                "boundaryFaceLight",
                                "(JJIIJJ)J",
                                false);
                            super.visitVarInsn(LLOAD, 18); // restore metadata for Voxy's emission adjustment
                            hooks[0]++;
                        }
                        super.visitMethodInsn(opcode, owner, name, desc, itf);
                    }
                };
            }
        }, 0);
        if (hooks[0] != 2) throw new IllegalStateException("Unsupported Voxy boundary lighting calls");
        return output.toByteArray();
    }
}
