package net.rasanovum.roxy.legacy.bridge;

import static org.junit.Assert.*;

import net.minecraft.client.renderer.texture.TextureAtlasSprite;

import org.junit.Test;

public class FloatingFlowerModelTest {

    @Test
    public void flowerUsesItsOwnCutoutSpriteAboveTaperedIsland() {
        TextureAtlasSprite petal = sprite("flower", 64), soil = sprite("soil", 32), top = sprite("top", 0);
        ModelSnapshot model = FloatingFlowerModel.geometry(petal, soil, top, 0x416347, 13);
        assertEquals(13, model.emission);
        assertEquals(0x416347, model.colour);
        assertFalse(model.translucent);
        assertEquals(10 * 24, model.vertices.length);
        for (int v = 0; v < model.vertices.length; v += 6) {
            int face = v / 24;
            TextureAtlasSprite icon = face >= 6 ? petal : face == 1 ? top : soil;
            float u = model.vertices[v + 3], y = model.vertices[v + 1];
            assertTrue(u >= icon.getMinU() && u <= icon.getMaxU());
            assertTrue(face >= 6 ? y >= .4f && y <= .9f : y >= .09f && y <= .4f);
            assertEquals(face == 1 ? 7 : face < 6 ? 3 : 1, (int) model.vertices[v + 5]);
        }
        assertNull(FloatingFlowerModel.capture(null, 0));
    }

    private static TextureAtlasSprite sprite(String name, int x) {
        TextureAtlasSprite sprite = new TextureAtlasSprite(name) {};
        sprite.setIconWidth(16);
        sprite.setIconHeight(16);
        sprite.initSprite(128, 128, x, 0, false);
        return sprite;
    }
}
