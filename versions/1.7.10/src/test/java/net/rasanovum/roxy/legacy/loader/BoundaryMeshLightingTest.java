package net.rasanovum.roxy.legacy.loader;

import static org.junit.Assert.*;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Paths;

import net.rasanovum.roxy.legacy.bridge.LegacyMapper;

import org.junit.Assume;
import org.junit.Test;

public class BoundaryMeshLightingTest {

    private static final int SELF = 0x32;
    private static final int OUTSIDE = 0x7f;
    private static final int INSIDE = 0xb4;

    @Test
    public void pinnedMesherSamplesBothSidesOfCutoutFacesAtSectionBoundaries() throws Exception {
        String jar = System.getProperty("roxy.voxyJar");
        Assume.assumeNotNull(jar);
        try (ExternalVoxyLoader loader = new ExternalVoxyLoader(
            Paths.get(jar),
            Files.createTempDirectory("roxy-light-"))) {
            Class<?> factory = loader.loadClass("me.cortex.voxy.client.core.rendering.building.RenderDataFactory");
            for (int axis = 0; axis < 2; axis++) {
                for (int side = 0; side < 2; side++) {
                    int outward = axis * 2 + side;
                    checkFaces(factory, axis, side, -1);
                    checkFaces(factory, axis, side, outward);
                    checkFaces(factory, axis, side, outward ^ 1);
                }
            }
        }
    }

    private static void checkFaces(Class<?> factory, int axis, int side, int selfLitFace) throws Exception {
        ClassLoader loader = factory.getClassLoader();
        Object mesher = factory
            .getConstructor(
                loader.loadClass("me.cortex.voxy.common.world.WorldEngine"),
                loader.loadClass("me.cortex.voxy.client.core.model.ModelFactory"),
                boolean.class)
            .newInstance(null, null, false);
        try {
            int layer = side * 31;
            int stride = axis == 0 ? 1024 : 32;
            int other = 11, x = 3;
            int row = axis == 0 ? layer * 32 + other : other * 32 + layer;
            int cell = row * 32 + x;
            long[] cells = (long[]) field(mesher, "sectionData");
            int[] mask = (int[]) field(mesher, "nonOpaqueMasks");
            mask[row] = 1 << x;
            // Prepared quad data uses bit 2 for directional geometry, with light at bit 55.
            cells[cell * 2] = 4 | (17L << 26) | (5L << 46) | ((long) SELF << 55);
            long metadata = 0x060606060606L;
            if (selfLitFace >= 0) metadata |= 8L << (selfLitFace * 8);
            cells[cell * 2 + 1] = metadata;
            cells[(cell + (side == 0 ? stride : -stride)) * 2] = (long) INSIDE << 55;

            // Across the boundary the mesher receives raw world voxels (light at bit 56).
            long[] boundary = (long[]) field(mesher, "neighboringFaces");
            boundary[((axis + 1) * 2 + side) * 1024 + other * 32 + x] = LegacyMapper
                .pack(0, 0, OUTSIDE & 15, OUTSIDE >>> 4);

            Method generate = factory.getDeclaredMethod("generateYZNonOpaqueOuterGeometry", int.class);
            generate.setAccessible(true);
            generate.invoke(mesher, axis);
            int[] counts = (int[]) field(mesher, "quadCounters");
            long buffer = (Long) field(mesher, "quadBufferPtr");
            Method read = Class.forName("org.lwjgl.system.MemoryUtil")
                .getMethod("memGetLong", long.class);
            for (int direction = 0; direction < 2; direction++) {
                int face = axis * 2 + direction, bucket = 2 + face;
                assertEquals("One directional quad per face", 1, counts[bucket]);
                long quad = (Long) read.invoke(null, buffer + bucket * 8L * 65536);
                int expected = direction == side ? OUTSIDE : INSIDE;
                assertEquals(
                    "Face " + face + ", boundary " + side + ", self-lit " + selfLitFace,
                    selfLitFace == face ? SELF : expected,
                    (quad >>> 55) & 255);
                assertEquals(face, quad & 7);
                assertEquals(17, (quad >>> 26) & 65535);
                assertEquals(5, (quad >>> 46) & 511);
            }
        } finally {
            factory.getMethod("free")
                .invoke(mesher);
        }
    }

    private static Object field(Object object, String name) throws ReflectiveOperationException {
        Field field = object.getClass()
            .getDeclaredField(name);
        field.setAccessible(true);
        return field.get(object);
    }
}
