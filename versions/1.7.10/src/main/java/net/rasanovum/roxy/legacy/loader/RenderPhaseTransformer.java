package net.rasanovum.roxy.legacy.loader;

import net.minecraft.launchwrapper.IClassTransformer;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

/** Draw distant terrain after opaque geometry and before Minecraft blends particles and weather. */
public final class RenderPhaseTransformer implements IClassTransformer {

    public byte[] transform(String name, String transformedName, byte[] bytes) {
        if (bytes == null || !"net.minecraft.client.renderer.EntityRenderer".equals(transformedName)) return bytes;
        ClassNode type = new ClassNode(Opcodes.ASM9);
        new ClassReader(bytes).accept(type, 0);
        int hooks = 0;
        for (MethodNode method : type.methods) {
            if (!method.desc.equals("(FJ)V")
                || !(method.name.equals("renderWorld") || method.name.equals("func_78471_a"))) continue;
            for (AbstractInsnNode instruction : method.instructions.toArray()) {
                // This unconditional stage also runs when debug views skip entities and particles.
                // Angelica can wrap the draw calls on either side of it.
                if (!(instruction instanceof LdcInsnNode) || !"destroyProgress".equals(((LdcInsnNode) instruction).cst))
                    continue;
                AbstractInsnNode enterStage = instruction.getNext();
                if (!(enterStage instanceof MethodInsnNode)
                    || !((MethodInsnNode) enterStage).desc.equals("(Ljava/lang/String;)V")) continue;
                InsnList handoff = new InsnList();
                handoff.add(new VarInsnNode(Opcodes.FLOAD, 1));
                handoff.add(
                    new MethodInsnNode(
                        Opcodes.INVOKESTATIC,
                        "net/rasanovum/roxy/legacy/terrain/ModernTerrain",
                        "beforeWorldEffects",
                        "(F)V",
                        false));
                method.instructions.insert(enterStage, handoff);
                hooks++;
            }
        }
        if (hooks != 1) throw new IllegalStateException("Roxy could not locate the world effects stage");
        ClassWriter output = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        type.accept(output);
        return output.toByteArray();
    }
}
