package net.rasanovum.roxy.legacy.bridge;

import static org.junit.Assert.*;

import java.lang.reflect.Proxy;

import net.minecraft.block.Block;
import net.minecraft.block.material.Material;
import net.minecraft.util.IIcon;
import net.minecraft.world.IBlockAccess;

import org.junit.Test;

public class TileModelFallbackTest {

    @Test
    public void rejectsErrorSpriteQuadsWithoutMatchingAnAdjacentLegitimateTexture() {
        IIcon error = icon("angelica:error_block_0", .5f);
        float[] vertices = new float[48];
        for (int v = 24; v < 48; v += 6) {
            vertices[v + 3] = .625f;
            vertices[v + 4] = .5f;
        }
        assertTrue(LegacyModelInputs.usesSprite(vertices, 24, error));
        assertFalse(LegacyModelInputs.usesSprite(vertices, 24, icon("mod:red_casing", .25f)));
        assertFalse(LegacyModelInputs.usesSprite(vertices, 0, error));
        vertices[45] = .626f;
        assertFalse(LegacyModelInputs.usesSprite(vertices, 24, error));
    }

    @Test
    public void missingFacesReuseRealMetadataTextureWithoutCallingTileDependentMethods() {
        final IIcon face = icon("mod:machine", .5f);
        final IIcon error = icon("angelica:error_block_0", .25f);
        final IIcon missing = icon("missingno", 0f);
        Block block = new Block(Material.iron) {

            @Override
            public IIcon getIcon(int side, int metadata) {
                assertEquals(513, metadata);
                return side == 5 ? face : side == 1 ? error : missing;
            }

            @Override
            public IIcon getIcon(IBlockAccess world, int x, int y, int z, int side) {
                throw new AssertionError("No live tile on cache restore");
            }

            @Override
            public int getLightValue(IBlockAccess world, int x, int y, int z) {
                throw new AssertionError("No live tile on cache restore");
            }
        };
        ModelSnapshot result = LegacyModelInputs.fallback(block, 513, null, 0, 0, 0);
        assertEquals(144, result.vertices.length);
        for (int i = 3; i < result.vertices.length; i += 6) assertTrue(result.vertices[i] >= .5f);
        assertFalse(LegacyModelInputs.usable(icon("angelica:error_block_1", .2f)));
        assertFalse(LegacyModelInputs.usable(null));
    }

    @Test
    public void contextualFacesReceiveObservedPositionEvenIfTileLightThrows() {
        IBlockAccess observed = (IBlockAccess) Proxy.newProxyInstance(
            getClass().getClassLoader(),
            new Class<?>[] { IBlockAccess.class },
            (proxy, method, args) -> null);
        final IIcon face = icon("mod:connected", .75f);
        Block block = new Block(Material.iron) {

            @Override
            public IIcon getIcon(IBlockAccess world, int x, int y, int z, int side) {
                assertSame(observed, world);
                assertArrayEquals(new int[] { 130, 42, -80 }, new int[] { x, y, z });
                return face;
            }

            @Override
            public int getLightValue(IBlockAccess world, int x, int y, int z) {
                throw new NullPointerException("Incomplete tile data");
            }
        };
        ModelSnapshot result = LegacyModelInputs.fallback(block, 9, observed, 130, 42, -80);
        assertEquals(0, result.emission);
        for (int i = 3; i < result.vertices.length; i += 6) assertTrue(result.vertices[i] >= .75f);
    }

    private static IIcon icon(String name, float min) {
        return (IIcon) Proxy.newProxyInstance(
            TileModelFallbackTest.class.getClassLoader(),
            new Class<?>[] { IIcon.class },
            (proxy, method, args) -> {
                switch (method.getName()) {
                    case "getIconName":
                        return name;
                    case "getMinU":
                    case "getMinV":
                        return min;
                    case "getMaxU":
                    case "getMaxV":
                        return min + .125f;
                    default:
                        throw new AssertionError(method.getName());
                }
            });
    }
}
