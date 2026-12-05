package net.rasanovum.roxy.legacy.bridge;

import static org.junit.Assert.*;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.Collections;

import net.minecraft.block.Block;
import net.minecraft.block.material.Material;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.util.IIcon;
import net.minecraft.world.IBlockAccess;

import org.junit.After;
import org.junit.Test;

import com.google.common.hash.Hasher;
import com.google.common.hash.Hashing;

public class ConnectedTexturesTest {

    @After
    public void clearResourceCache() {
        ConnectedTextures.clear();
    }

    @Test
    public void extendedMetadataMatchesItsOwnSpriteAndCachesOrdinaryStates() throws Exception {
        IIcon ordinary = icon("plain", 0, 1), connected = icon("joined", 0, 1);
        int[] calls = { 0 };
        Block block = new Block(Material.rock) {

            @Override
            public IIcon getIcon(int side, int meta) {
                calls[0]++;
                return meta == 513 ? connected : ordinary;
            }
        };
        // Populate a resource-pack tile rule as Angelica would after stitching, without starting Minecraft.
        ConnectedTextures.applies(block, 0);
        setIndex("tiles", Collections.singletonMap("joined", Collections.emptyList()));
        assertFalse(ConnectedTextures.applies(block, 1));
        assertTrue(ConnectedTextures.applies(block, 513));
        int classified = calls[0];
        assertFalse(ConnectedTextures.applies(block, 1));
        assertTrue(ConnectedTextures.applies(block, 513));
        assertEquals("", ConnectedTextures.signature(block, 1, null, 0, 0, 0));
        assertEquals(classified, calls[0]);
    }

    public static final class CompactRule {

        public final String properties = "tilepack:mcpatcher/ctm/glass.properties";
        static int selectedFace, bits, clears;

        public static IIcon resolve(IIcon icon, Block block, IBlockAccess world, int x, int y, int z, int face) {
            selectedFace = face;
            return icon;
        }

        public static CompactRule current() {
            return new CompactRule();
        }

        public static void clear() {
            clears++;
        }

        public CompactRule context() {
            return this;
        }

        public int face() {
            return selectedFace;
        }

        public void flip() {}

        public int neighbors(CompactRule state, IIcon icon) {
            return bits;
        }
    }

    @Test
    public void compactGlassKeysUseQuadrantsAndVisibilityEvenInPassZero() throws Exception {
        int[] visible = { 63 };
        IIcon texture = new TextureAtlasSprite("glass") {};
        Block block = new Block(Material.glass) {

            @Override
            public IIcon getIcon(IBlockAccess world, int x, int y, int z, int side) {
                return texture;
            }

            @Override
            public boolean shouldSideBeRendered(IBlockAccess world, int x, int y, int z, int side) {
                return (visible[0] & (1 << side)) != 0;
            }
        };
        ConnectedTextures.applies(block, 0);
        setIndex("blocks", Collections.singletonMap(block, Collections.emptyList()));
        Class<CompactRule> rule = CompactRule.class;
        setIndex(
            "resolve",
            rule.getMethod(
                "resolve",
                IIcon.class,
                Block.class,
                IBlockAccess.class,
                int.class,
                int.class,
                int.class,
                int.class));
        setIndex("current", rule.getMethod("current"));
        setIndex("compact", rule.getMethod("context"));
        setIndex("state", rule.getMethod("context"));
        setIndex("faceNumber", rule.getMethod("face"));
        setIndex("flip", rule.getMethod("flip"));
        setIndex("properties", rule.getField("properties"));
        setIndex("neighborBits", rule.getMethod("neighbors", rule, IIcon.class));
        setIndex("clear", rule.getMethod("clear"));

        assertFalse(ConnectedTextures.forceAllFaces(block));
        CompactRule.bits = 0;
        CompactRule.clears = 0;
        String isolated = ConnectedTextures.signature(block, 1, null, 0, 0, 0);
        assertTrue(isolated.matches("[0-9a-f]{32}"));
        CompactRule.bits = 255;
        String joined = ConnectedTextures.signature(block, 1, null, 0, 0, 0);
        assertNotEquals(isolated, joined);
        visible[0] = 62;
        assertNotEquals(joined, ConnectedTextures.signature(block, 1, null, 0, 0, 0));
        visible[0] = 0;
        assertTrue(ConnectedTextures.fullyHidden(block, null, 0, 0, 0));
        assertEquals("hidden", ConnectedTextures.signature(block, 1, null, 0, 0, 0));
        assertEquals(17, CompactRule.clears);
    }

    private static void setIndex(String name, Object value) throws ReflectiveOperationException {
        Field pack = ConnectedTextures.class.getDeclaredField("pack");
        pack.setAccessible(true);
        Object index = pack.get(null);
        Field field = index.getClass()
            .getDeclaredField(name);
        field.setAccessible(true);
        field.set(index, value);
    }

    @Test
    public void subtexturesWithTheSameNameSurviveAnAtlasRearrangement() {
        IIcon original = icon("tile", .25f, .5f), moved = icon("tile", .75f, .875f);
        int[] upper = ConnectedTextures.relativeRect(icon("tile", .25f, .375f), original);
        assertArrayEquals(new int[] { 0, 2048, 0, 2048 }, upper);
        assertArrayEquals(upper, ConnectedTextures.relativeRect(icon("tile", .75f, .8125f), moved));
        assertArrayEquals(
            new int[] { 2048, 4096, 2048, 4096 },
            ConnectedTextures.relativeRect(icon("tile", .375f, .5f), original));
    }

    @Test
    public void nativeConnectionsIncludeDiagonalAndFrontLayerButIgnoreCoordinates() throws Exception {
        Block block = new Block(Material.glass) {};
        String isolated = neighborhood(block, 0, 0, 0, 0, 0, 0, 0);
        String diagonal = neighborhood(block, 10, 30, -90, -1, 0, 1, 513);
        String front = neighborhood(block, 10, 30, -90, -1, 1, 1, 513);
        assertNotEquals(isolated, diagonal);
        assertNotEquals(diagonal, front);
        assertEquals(front, neighborhood(block, -100, 6, 45, -1, 1, 1, 513));
        assertEquals(isolated, neighborhood(block, 10, 30, -90, -1, 0, 1, 1));
    }

    private static String neighborhood(Block block, int x, int y, int z, int dx, int dy, int dz, int neighborMeta)
        throws Exception {
        IBlockAccess world = (IBlockAccess) Proxy.newProxyInstance(
            ConnectedTexturesTest.class.getClassLoader(),
            new Class<?>[] { IBlockAccess.class },
            (proxy, method, args) -> {
                if (method.getName()
                    .equals("getBlockMetadata")) return neighborMeta;
                if (method.getName()
                    .equals("getBlock"))
                    return (Integer) args[0] == x + dx && (Integer) args[1] == y + dy && (Integer) args[2] == z + dz
                        ? block
                        : null;
                throw new AssertionError(method.getName());
            });
        Hasher hash = Hashing.murmur3_128()
            .newHasher();
        ConnectedTextures.extraConnections(hash, block, 513, world, x, y, z);
        return hash.hash()
            .toString();
    }

    private static IIcon icon(String name, float min, float max) {
        return (IIcon) Proxy.newProxyInstance(
            ConnectedTexturesTest.class.getClassLoader(),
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
                        return max;
                    default:
                        throw new AssertionError(method.getName());
                }
            });
    }
}
