package net.rasanovum.roxy.legacy.bridge;

import static org.junit.Assert.*;

import org.junit.Test;

public class CapturedQuadReaderTest {

    @Test
    public void pooledBackingArrayMatchesGettersWithoutReflectingOverEachCoordinate() throws Exception {
        CapturedQuadReader reader = new CapturedQuadReader(Quad.class, Quad.class, Layout.class);
        Quad pooled = new Quad();
        Quad custom = new Quad() {};
        float[] packed = new float[48], getters = new float[48];
        reader.copy(pooled, packed, 24, 0xffffff, false, true);
        reader.copy(custom, getters, 24, 0xffffff, false, true);
        assertArrayEquals(getters, packed, 0);
        assertEquals(0, pooled.getters);
        assertEquals(21, custom.getters);
        assertEquals(-37.25f, packed[24], 0);
        assertEquals(4.5f, packed[46], 0);
        assertEquals(LegacyVertexColour.metadata(0xff3157da, 0xffffff, true, true), (int) packed[47]);
    }

    @Test
    public void unrecognizedLayoutUsesTheCachedViewMethods() throws Exception {
        CapturedQuadReader reader = new CapturedQuadReader(Quad.class, Quad.class, Object.class);
        Quad quad = new Quad();
        reader.copy(quad, new float[24], 0, 0xffffff, true, false);
        assertEquals(21, quad.getters);
    }

    public static final class Layout {

        public static final int X_INDEX = 0, Y_INDEX = 1, Z_INDEX = 2, TEX_X_INDEX = 3, TEX_Y_INDEX = 4,
            COLOR_INDEX = 5, VERTEX_SIZE = 8;
    }

    public static class Quad {

        private final int[] data = new int[32];
        int getters;

        Quad() {
            for (int v = 0; v < 4; v++) {
                for (int i = 0; i < 5; i++) data[v * 8 + i] = Float.floatToRawIntBits(v * .5f + i - 1f);
                data[v * 8 + 5] = 0xff3157da;
            }
            data[0] = Float.floatToRawIntBits(-37.25f);
        }

        public int[] getDataArray() {
            return data;
        }

        public boolean hasDirectionalShading() {
            return true;
        }

        public float getX(int v) {
            return coordinate(v, 0);
        }

        public float getY(int v) {
            return coordinate(v, 1);
        }

        public float getZ(int v) {
            return coordinate(v, 2);
        }

        public float getTexU(int v) {
            return coordinate(v, 3);
        }

        public float getTexV(int v) {
            return coordinate(v, 4);
        }

        public int getColor(int v) {
            getters++;
            return data[v * 8 + 5];
        }

        private float coordinate(int v, int i) {
            getters++;
            return Float.intBitsToFloat(data[v * 8 + i]);
        }
    }
}
