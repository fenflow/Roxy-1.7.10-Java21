package net.rasanovum.roxy.legacy.bridge;

import static org.junit.Assert.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;

import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.util.IIcon;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class ObservedModelStoreTest {

    @Rule
    public TemporaryFolder temporary = new TemporaryFolder();

    private static final String BLOCK = "example:tile";

    private static class Atlas implements ObservedModelStore.Atlas {

        final TextureAtlasSprite sprite = new TextureAtlasSprite("example:face") {};

        Atlas(int x) {
            sprite.setIconWidth(16);
            sprite.setIconHeight(32);
            sprite.initSprite(128, 128, x, x, false);
        }

        public IIcon named(String name) {
            return sprite;
        }

        public IIcon find(float u, float v) {
            return sprite;
        }

        ModelSnapshot model() {
            float[] vertices = new float[24];
            for (int v = 0; v < 4; v++) {
                vertices[v * 6] = v % 2;
                vertices[v * 6 + 3] = sprite.getInterpolatedU(v % 2 * 16);
                vertices[v * 6 + 4] = sprite.getInterpolatedV(v / 2 * 16);
                vertices[v * 6 + 5] = 7;
            }
            return new ModelSnapshot(vertices, false, false, true, 4, 0x123456, Collections.singletonMap(7, 0x654321));
        }
    }

    @Test
    public void reopeningWorldAfterAtlasRestitchKeepsGeometryAndResolvesNewUvs() {
        Path database = temporary.getRoot()
            .toPath();
        Atlas old = new Atlas(0), restitched = new Atlas(64);
        new ObservedModelStore(database, old).put(BLOCK, 65535, old.model());
        ObservedModelStore reopened = new ObservedModelStore(database, restitched);
        ModelSnapshot result = reopened.get(BLOCK, 65535);
        assertNotNull(result);
        assertArrayEquals(restitched.model().vertices, result.vertices, 0.000001f);
        assertTrue(result.translucent);
        assertEquals(4, result.emission);
        assertEquals(0x654321, result.colour(7));
        assertEquals(0x123456, result.colour(8));
        assertNull(reopened.get(BLOCK, 15));
        Atlas removedSprite = new Atlas(0) {

            public IIcon named(String name) {
                return new TextureAtlasSprite("missingno") {};
            }
        };
        assertNull(new ObservedModelStore(database, removedSprite).get(BLOCK, 65535));
    }

    @Test
    public void badReplacementAndUnreadableEntriesFallBackIndependently() throws Exception {
        Path database = temporary.getRoot()
            .toPath();
        Atlas atlas = new Atlas(0);
        ObservedModelStore store = new ObservedModelStore(database, atlas);
        store.put(BLOCK, 0, atlas.model());
        ModelSnapshot crossesSprites = atlas.model();
        crossesSprites.vertices[3] = 0.9f;
        store.put(BLOCK, 0, crossesSprites);
        assertArrayEquals(atlas.model().vertices, store.get(BLOCK, 0).vertices, 0.000001f);
        Path saved;
        try (java.util.stream.Stream<Path> entries = Files.list(database.resolve("observed-models"))) {
            Path[] files = entries.toArray(Path[]::new);
            assertEquals(1, files.length);
            saved = files[0];
        }
        Files.write(saved, new byte[] { 1, 2, 3 });
        assertNull(store.get(BLOCK, 0));
        store.put(BLOCK, 0, atlas.model());
        assertNotNull(store.get(BLOCK, 0));
    }
}
