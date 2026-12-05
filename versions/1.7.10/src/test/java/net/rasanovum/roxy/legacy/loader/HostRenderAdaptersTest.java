package net.rasanovum.roxy.legacy.loader;

import static org.junit.Assert.*;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;

import org.junit.Assume;
import org.junit.Test;

public class HostRenderAdaptersTest {

    @Test
    public void angelicaPacksSignedSectionCoordinatesInVoxyOrder() throws Exception {
        String jar = System.getProperty("roxy.angelicaJar");
        Assume.assumeNotNull(jar);
        try (URLClassLoader host = new URLClassLoader(
            new URL[] { new File(jar).toURI()
                .toURL() },
            getClass().getClassLoader())) {
            Method pack = Class.forName("org.embeddedt.embeddium.impl.util.PositionUtil", true, host)
                .getMethod("packSection", int.class, int.class, int.class);
            for (int[] xyz : new int[][] { { -1025, 15, 288 }, { 2999, 0, -6742 }, { -1, -1, -1 },
                { 0x1fffff, 0x7ffff, -0x200000 } }) {
                long expected = ((long) (xyz[0] & 0x3fffff) << 42) | ((long) (xyz[2] & 0x3fffff) << 20)
                    | (xyz[1] & 0xfffffL);
                assertEquals(expected, ((Number) pack.invoke(null, xyz[0], xyz[1], xyz[2])).longValue());
            }
        }
    }

    @Test
    public void theSameOptionReflectsRenderDistanceChanges() throws Exception {
        Class<?> game = Class.forName("net.rasanovum.roxy.legacy.modern.PlatformGame");
        Field distance = game.getField("renderDistance");
        int previous = distance.getInt(null);
        try {
            Object options = game.getField("field_1690")
                .get(
                    game.getMethod("method_1551")
                        .invoke(null));
            Method get = options.getClass()
                .getMethod("method_42503");
            Object option = get.invoke(options);
            Method value = option.getClass()
                .getMethod("method_41753");
            for (int chunks : new int[] { 8, 32, 4 }) {
                distance.setInt(null, chunks);
                assertSame(option, get.invoke(options));
                assertEquals(chunks, value.invoke(option));
            }
        } finally {
            distance.setInt(null, previous);
        }
    }
}
