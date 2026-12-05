package net.rasanovum.roxy.legacy.loader;

import static org.junit.Assert.*;

import java.io.InputStream;
import java.util.zip.ZipFile;

import org.junit.Assume;
import org.junit.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

/** Guard the different semantics of DSA texture-unit clears and the pinned renderer's legacy cleanup. */
public class NormalFrameBindingAbiTest {

    @Test
    public void pinnedCleanupClearsAllTargetsOnSevenUnitsAndTwoDimensionalTargetsAndSamplersOnTwelve()
        throws Exception {
        String path = System.getProperty("roxy.voxyJar");
        Assume.assumeNotNull(path);
        try (ZipFile jar = new ZipFile(path)) {
            String core = "me/cortex/voxy/client/core/";
            MethodNode hiz = method(
                jar.getInputStream(jar.getEntry(core + "rendering/util/HiZBuffer2.class")),
                "buildMipChain");
            assertEquals(7, clearLoopLimit(hiz, "glBindTextureUnit"));
            MethodNode frame = method(
                jar.getInputStream(jar.getEntry(core + "VoxyRenderSystem.class")),
                "renderOpaque");
            assertEquals(12, clearLoopLimit(frame, "_bindTexture"));
            assertEquals(12, clearLoopLimit(frame, "glBindSampler"));
        }
        String bridge = "/net/rasanovum/roxy/legacy/modern/PlatformClient$";
        MethodNode adapter = method(getClass().getResourceAsStream(bridge + "GLState.class"), "_bindTexture");
        boolean twoDimensional = false;
        for (AbstractInsnNode i : adapter.instructions.toArray()) if (i instanceof MethodInsnNode) {
            assertEquals("glBindTexture", ((MethodInsnNode) i).name);
            AbstractInsnNode texture = previous(i);
            assertEquals(Opcodes.ILOAD, texture.getOpcode());
            assertEquals(0x0de1, ((IntInsnNode) previous(texture)).operand); // GL_TEXTURE_2D
            twoDimensional = true;
        }
        assertTrue(twoDimensional);
        // Upstream Iris additionally clears 16 samplers. The legacy adapter intentionally defers to the host.
        MethodNode iris = method(getClass().getResourceAsStream(bridge + "Iris.class"), "clearIrisSamplers");
        for (AbstractInsnNode i : iris.instructions.toArray())
            if (i.getOpcode() >= 0) assertEquals(Opcodes.RETURN, i.getOpcode());
    }

    private static int clearLoopLimit(MethodNode method, String name) {
        for (AbstractInsnNode i : method.instructions.toArray()) {
            if (!(i instanceof MethodInsnNode) || !name.equals(((MethodInsnNode) i).name)
                || previous(i).getOpcode() != Opcodes.ICONST_0) continue;
            for (AbstractInsnNode before = i.getPrevious(); before != null; before = before.getPrevious())
                if (before.getOpcode() == Opcodes.IF_ICMPGE) return ((IntInsnNode) previous(before)).operand;
        }
        throw new AssertionError("Missing zero-bind loop for " + name);
    }

    private static AbstractInsnNode previous(AbstractInsnNode node) {
        do {
            node = node.getPrevious();
        } while (node.getOpcode() < 0);
        return node;
    }

    private static MethodNode method(InputStream input, String name) throws Exception {
        ClassNode type = new ClassNode();
        try (InputStream stream = input) {
            assertNotNull(stream);
            new ClassReader(stream).accept(type, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        }
        for (MethodNode method : type.methods) if (method.name.equals(name)) return method;
        throw new AssertionError("Missing " + type.name + "." + name);
    }
}
