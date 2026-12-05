package net.rasanovum.roxy.legacy.loader;

import static org.junit.Assert.*;

import net.rasanovum.roxy.legacy.bridge.LegacyVertexColour;

import org.junit.Test;

public class LegacyVertexColourTest {

    @Test
    public void staticMaterialChannelsMultiplyTheAtlasSampleAndKeepAlphaAndRenderFlags() {
        // A red material leaves only the low (red) byte of an ABGR atlas sample.
        int red = LegacyVertexColour.metadata(0xff0000ff, 0xffffff, true, true);
        assertEquals(red, (int) (float) red);
        assertEquals(3, red & 7);
        assertEquals(0x7f000056, LegacyVertexColour.applyMaterialTint(0x7fcba956, red));
        assertEquals(0x00000056, LegacyVertexColour.applyMaterialTint(0x00cba956, red));
        int blue = LegacyVertexColour.metadata(0xffff0000, 0xffffff, false, true);
        assertEquals(0xffcb0000, LegacyVertexColour.applyMaterialTint(0xffcba956, blue));
        int neutral = LegacyVertexColour.metadata(0xff414141, 0xffffff, false, true);
        assertEquals(0xff414141, LegacyVertexColour.applyMaterialTint(0xffffffff, neutral));
    }

    @Test
    public void biomeTintOrdinaryModelsAndDirectionalGreyKeepTheirOriginalFlagsAndAtlasPixels() {
        assertEquals(7, LegacyVertexColour.metadata(0xff4080c0, 0x123456, true, true));
        assertEquals(3, LegacyVertexColour.metadata(0xff999999, 0xffffff, true, true));
        assertEquals(1, LegacyVertexColour.metadata(0xff4080c0, 0xffffff, false, false));
        assertEquals(1, LegacyVertexColour.metadata(0xff414141, 0xffffff, false, false));
        for (int flags : new int[] { 1, 3, 5, 7 })
            assertEquals(0x7fcba956, LegacyVertexColour.applyMaterialTint(0x7fcba956, flags));
    }

    @Test
    public void detectsShadeAlreadyAppliedByRenderBlocks() {
        assertTrue(LegacyVertexColour.hasDirectionalShade(0xff7f7f7f, 0xffffff));
        assertTrue(LegacyVertexColour.hasDirectionalShade(0xff999999, 0xffffff));
        assertTrue(LegacyVertexColour.hasDirectionalShade(0xffcccccc, 0xffffff));
        assertTrue(LegacyVertexColour.hasDirectionalShade(0xff203040, 0x80_60_40));
        assertFalse(LegacyVertexColour.hasDirectionalShade(0xffffffff, 0xffffff));
        assertFalse(LegacyVertexColour.hasDirectionalShade(0xff406080, 0x80_60_40));
        assertFalse(LegacyVertexColour.hasDirectionalShade(0xff000000, 0x000000));
    }
}
