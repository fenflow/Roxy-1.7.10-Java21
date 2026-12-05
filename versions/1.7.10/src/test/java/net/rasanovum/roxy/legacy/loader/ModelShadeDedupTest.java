package net.rasanovum.roxy.legacy.loader;

import static org.junit.Assert.*;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.locks.ReentrantLock;

import org.junit.Assume;
import org.junit.Test;

public class ModelShadeDedupTest {

    @Test
    public void pinnedBakerKeepsBothGpuShadeModesInEitherInsertionOrder() throws Exception {
        String jar = System.getProperty("roxy.voxyJar");
        Assume.assumeNotNull(jar);
        try (ExternalVoxyLoader loader = new ExternalVoxyLoader(
            Paths.get(jar),
            Files.createTempDirectory("roxy-shade-dedup-"))) {
            checkOrder(loader, false);
            checkOrder(loader, true);
        }
    }

    private static void checkOrder(ClassLoader loader, boolean firstShaded) throws Exception {
        Class<?> type = loader.loadClass("me.cortex.voxy.client.core.model.ModelFactory");
        Class<?> faceType = loader.loadClass("me.cortex.voxy.client.core.model.ColourDepthTextureData");
        Class<?> stateType = loader.loadClass("net.rasanovum.roxy.legacy.modern.BlockState");
        Class<?> layerType = loader.loadClass("net.rasanovum.roxy.legacy.modern.PlatformTypes$Layer");
        // The constructor uploads the live OpenGL atlas. Exercise the real CPU bake and upload bytes headlessly.
        Class<?> unsafe = Class.forName("sun.misc.Unsafe");
        Object factory = unsafe.getMethod("allocateInstance", Class.class)
            .invoke(field(unsafe, "theUnsafe").get(null), type);
        int[] mappings = new int[4];
        Arrays.fill(mappings, -1);
        field(type, "idMappings").set(factory, mappings);
        field(type, "metadataCache").set(factory, new long[4]);
        field(type, "biomes").set(factory, new ArrayList<>());
        field(type, "modelsRequiringBiomeColours").set(factory, new ArrayList<>());
        field(type, "blockStatesInFlightLock").set(factory, new ReentrantLock());
        Object keys = initializeField(factory, "modelTexture2id");
        keys.getClass()
            .getMethod("defaultReturnValue", int.class)
            .invoke(keys, -1);
        Object inFlight = initializeField(factory, "blockStatesInFlight");
        Object state = stateType.getConstructor(String.class, int.class, int.class)
            .newInstance("minecraft:air", 0, 0);
        Object layer = layerType.getField("SOLID")
            .get(null);
        int[] pixels = new int[256], depths = new int[256];
        Arrays.fill(pixels, 0xff565656);
        Arrays.fill(depths, 1); // flat, written face
        Object[] faces = (Object[]) Array.newInstance(faceType, 6);
        Arrays.fill(
            faces,
            faceType.getConstructor(int[].class, int[].class, int.class, int.class)
                .newInstance(pixels, depths, 16, 16));
        Method process = type.getDeclaredMethod(
            "processTextureBakeResult",
            int.class,
            stateType,
            faces.getClass(),
            boolean.class,
            boolean.class,
            layerType);
        process.setAccessible(true);
        for (int id = 0; id < mappings.length; id++) {
            boolean shaded = (id & 1) == 0 ? firstShaded : !firstShaded;
            inFlight.getClass()
                .getMethod("add", int.class)
                .invoke(inFlight, id);
            Object upload = process.invoke(factory, id, state, faces, shaded, false, layer);
            if (id < 2) {
                assertNotNull("Each shade mode needs its own model upload", upload);
                try {
                    Object model = field(upload.getClass(), "model").get(upload);
                    long address = model.getClass()
                        .getField("address")
                        .getLong(model);
                    int flags = (Integer) Class.forName("org.lwjgl.system.MemoryUtil")
                        .getMethod("memGetInt", long.class)
                        .invoke(null, address + 6 * 4);
                    assertEquals("Uploaded model shade bit", shaded, (flags & 8) != 0);
                } finally {
                    Method free = upload.getClass()
                        .getDeclaredMethod("free");
                    free.setAccessible(true);
                    free.invoke(upload);
                }
            } else {
                assertNull("An identical shade mode must reuse the existing model", upload);
                assertEquals(mappings[id - 2], mappings[id]);
            }
        }
        assertNotEquals(mappings[0], mappings[1]);
    }

    private static Object initializeField(Object target, String name) throws Exception {
        Field field = field(target.getClass(), name);
        Object value = field.getType()
            .getConstructor()
            .newInstance();
        field.set(target, value);
        return value;
    }

    private static Field field(Class<?> type, String name) throws NoSuchFieldException {
        Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }
}
