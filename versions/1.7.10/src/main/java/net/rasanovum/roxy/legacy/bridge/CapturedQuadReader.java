package net.rasanovum.roxy.legacy.bridge;

import java.lang.reflect.Method;

/** Reads GTNHLib's pooled ModelQuad while its capture session still owns the backing array. */
final class CapturedQuadReader {

    private static final String MODEL = "com.gtnewhorizon.gtnhlib.client.renderer.cel.";
    private final Method[] coordinates;
    private final Method colour, shade, packedData;
    private final Class<?> packedType;

    static CapturedQuadReader load() throws ReflectiveOperationException {
        Class<?> view = Class.forName(MODEL + "model.quad.ModelQuadView");
        try {
            return new CapturedQuadReader(
                view,
                Class.forName(MODEL + "model.quad.ModelQuad"),
                Class.forName(MODEL + "util.ModelQuadUtil"));
        } catch (ClassNotFoundException | LinkageError missingLayout) {
            return new CapturedQuadReader(view, null, null);
        }
    }

    CapturedQuadReader(Class<?> view, Class<?> model, Class<?> layout) throws ReflectiveOperationException {
        coordinates = new Method[] { view.getMethod("getX", int.class), view.getMethod("getY", int.class),
            view.getMethod("getZ", int.class), view.getMethod("getTexU", int.class),
            view.getMethod("getTexV", int.class) };
        colour = view.getMethod("getColor", int.class);
        shade = view.getMethod("hasDirectionalShading");
        packedType = model;
        Method data = null;
        if (model != null && layout != null) try {
            // The fast path relies only on the published CEL layout. Other layouts use the view's getters.
            String[] fields = { "X_INDEX", "Y_INDEX", "Z_INDEX", "TEX_X_INDEX", "TEX_Y_INDEX", "COLOR_INDEX" };
            boolean supported = layout.getField("VERTEX_SIZE")
                .getInt(null) == 8;
            for (int i = 0; i < fields.length; i++) supported &= layout.getField(fields[i])
                .getInt(null) == i;
            Method getter = model.getMethod("getDataArray");
            if (supported && getter.getReturnType() == int[].class) data = getter;
        } catch (ReflectiveOperationException | SecurityException | LinkageError unavailable) {}
        packedData = data;
    }

    void copy(Object quad, float[] out, int start, int blockColour, boolean standardShade, boolean materialColours)
        throws ReflectiveOperationException {
        // Subclasses may override individual view getters and must keep their own semantics.
        int[] packed = packedData != null && quad.getClass() == packedType ? (int[]) packedData.invoke(quad) : null;
        boolean fast = packed != null && packed.length >= 32;
        int abgr = fast ? packed[5] : ((Number) colour.invoke(quad, 0)).intValue();
        boolean shaded = standardShade || (Boolean) shade.invoke(quad)
            || LegacyVertexColour.hasDirectionalShade(abgr, blockColour);
        int flags = LegacyVertexColour.metadata(abgr, blockColour, shaded, materialColours);
        for (int vertex = 0; vertex < 4; vertex++) {
            if (fast) {
                for (int i = 0; i < 5; i++) out[start++] = Float.intBitsToFloat(packed[vertex * 8 + i]);
            } else {
                for (Method coordinate : coordinates)
                    out[start++] = ((Number) coordinate.invoke(quad, vertex)).floatValue();
            }
            out[start++] = flags;
        }
    }
}
