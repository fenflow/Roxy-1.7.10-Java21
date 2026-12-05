package net.rasanovum.roxy.legacy.bridge;

/** RenderBlocks writes directional shade into vertex colour before GTNHLib captures the quad. */
public final class LegacyVertexColour {

    static final int DIRECTIONAL_SHADE = 2;
    // The capture stores metadata in a float. These 22 integer bits survive that conversion exactly.
    private static final int MATERIAL_FLAG = 8;
    static final int MAX_METADATA = (1 << 22) - 1;

    private LegacyVertexColour() {}

    public static int metadata(int abgr, int blockTint, boolean shaded, boolean materialColours) {
        int flags = 1 | (shaded ? DIRECTIONAL_SHADE : 0);
        int r = abgr & 255, g = (abgr >>> 8) & 255, b = (abgr >>> 16) & 255;
        boolean grey = r == g && g == b;
        if (blockTint != 0xffffff) return grey ? flags : flags | 4;
        if (!materialColours || (grey && (r == 255 || (shaded && hasDirectionalShade(abgr, 0xffffff))))) return flags;
        return flags | MATERIAL_FLAG | (quantize(r) << 4) | (quantize(g) << 10) | (quantize(b) << 16);
    }

    private static int quantize(int channel) {
        return (channel * 63 + 127) / 255;
    }

    /** Invoked after the external rasterizer's atlas lookup, before alpha test or blending. Both colours are ABGR. */
    public static int applyMaterialTint(int sample, int metadata) {
        if ((metadata & MATERIAL_FLAG) == 0) return sample;
        int r = ((sample & 255) * ((metadata >>> 4) & 63) + 31) / 63;
        int g = (((sample >>> 8) & 255) * ((metadata >>> 10) & 63) + 31) / 63;
        int b = (((sample >>> 16) & 255) * ((metadata >>> 16) & 63) + 31) / 63;
        return (sample & 0xff000000) | (b << 16) | (g << 8) | r;
    }

    public static boolean hasDirectionalShade(int abgr, int tint) {
        for (float factor : new float[] { 0.5f, 0.6f, 0.8f }) {
            if (matches(abgr, 0xffffff, factor) || matches(abgr, tint, factor)) return true;
        }
        return false;
    }

    private static boolean matches(int abgr, int rgb, float factor) {
        if ((rgb & 0xffffff) == 0) return false;
        for (int channel = 0; channel < 3; channel++) {
            int actual = (abgr >>> (channel * 8)) & 255;
            int expected = (int) (((rgb >>> ((2 - channel) * 8)) & 255) * factor);
            if (Math.abs(actual - expected) > 1) return false;
        }
        return true;
    }
}
