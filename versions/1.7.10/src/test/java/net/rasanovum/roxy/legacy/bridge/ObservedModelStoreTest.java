package net.rasanovum.roxy.legacy.bridge;

import static org.junit.Assert.*;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.UUID;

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
        try (ObservedModelStore first = new ObservedModelStore(database, old)) {
            first.put(BLOCK, 65535, old.model());
        }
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
    public void restoresDirectionalLightingOnOldStandardCubeVariantsWithoutChangingTheirTextureOrTint() {
        Path database = temporary.getRoot()
            .toPath();
        Atlas atlas = new Atlas(0);
        String variant = BLOCK + "#" + UUID.randomUUID();
        for (int flags : new int[] { 5, 0x23619 }) {
            ModelSnapshot model = atlas.model();
            for (int i = 5; i < model.vertices.length; i += 6) model.vertices[i] = flags;
            try (ObservedModelStore store = new ObservedModelStore(database, atlas)) {
                store.put(variant, 7, model);
            }
            try (ObservedModelStore reopened = new ObservedModelStore(database, atlas)) {
                ModelSnapshot fixed = reopened.get(variant, 7, true);
                assertArrayEquals(model.vertices, reopened.get(variant, 7).vertices, 0.000001f);
                for (int i = 5; i < model.vertices.length; i += 6) model.vertices[i] = flags | 2;
                assertArrayEquals(model.vertices, fixed.vertices, 0.000001f);
                assertEquals(model.colour(7), fixed.colour(7));
            }
        }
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
        store.close();
        Path saved;
        try (java.util.stream.Stream<Path> entries = Files.list(database.resolve("observed-models"))) {
            Path[] files = entries.toArray(Path[]::new);
            assertEquals(1, files.length);
            saved = files[0];
        }
        Files.write(saved, new byte[] { 1, 2, 3 });
        store = new ObservedModelStore(database, atlas);
        assertNull(store.get(BLOCK, 0));
        store.put(BLOCK, 0, atlas.model());
        assertNotNull(store.get(BLOCK, 0));
        store.close();
    }

    @Test
    public void onlyStaticMaterialColoursNeedTheExtendedMetadataFormat() throws Exception {
        Path database = temporary.getRoot()
            .toPath();
        Atlas atlas = new Atlas(0);
        ObservedModelStore store = new ObservedModelStore(database, atlas);
        ModelSnapshot model = atlas.model();
        store.put(BLOCK, 0, model);
        store.close();
        Path file;
        try (java.util.stream.Stream<Path> files = Files.list(database.resolve("observed-models"))) {
            file = files.findFirst()
                .get();
        }
        try (DataInputStream in = new DataInputStream(Files.newInputStream(file))) {
            assertEquals(0x524d3101, in.readInt());
        }
        int flags = LegacyVertexColour.metadata(0xff3157da, 0xffffff, true, true);
        for (int i = 5; i < model.vertices.length; i += 6) model.vertices[i] = flags;
        store = new ObservedModelStore(database, atlas);
        store.put(BLOCK, 0, model);
        store.close();
        try (DataInputStream in = new DataInputStream(Files.newInputStream(file))) {
            assertEquals(0x524d3102, in.readInt());
        }
        assertArrayEquals(model.vertices, store.get(BLOCK, 0).vertices, 0.000001f);
    }

    @Test
    public void enclosedConnectedGlassCanPersistZeroVisibleFaces() {
        ObservedModelStore store = new ObservedModelStore(
            temporary.getRoot()
                .toPath(),
            new Atlas(0));
        ModelSnapshot empty = new ModelSnapshot(new float[0], false, false, true, 0, 0xffffff);
        store.put(BLOCK, 0, empty);
        ModelSnapshot restored = store.get(BLOCK, 0);
        assertNotNull(restored);
        assertTrue(restored.translucent);
        assertEquals(0, restored.vertices.length);
        store.close();
    }

    @Test
    public void immediateReadsAndWorldReopenSeeTheLastQueuedReplacement() throws Exception {
        Path database = temporary.getRoot()
            .toPath();
        Atlas atlas = new Atlas(0);
        ModelSnapshot latest = atlas.model();
        try (ObservedModelStore store = new ObservedModelStore(database, atlas)) {
            for (int generation = 0; generation < 40; generation++) {
                latest = atlas.model();
                latest.vertices[0] = generation / 40f;
                store.put(BLOCK, 0, latest);
                assertArrayEquals(latest.vertices, store.get(BLOCK, 0).vertices, 0.000001f);
            }
        }
        try (ObservedModelStore reopened = new ObservedModelStore(database, atlas)) {
            assertArrayEquals(latest.vertices, reopened.get(BLOCK, 0).vertices, 0.000001f);
        }
        try (java.util.stream.Stream<Path> entries = Files.list(database.resolve("observed-models"))) {
            assertEquals(1, entries.count());
        }
    }

    @Test
    public void appearanceWritesShareOneLogAndImmediateAndReopenedReadsUseTheLatestGeometry() throws Exception {
        Path database = temporary.getRoot()
            .toPath();
        Atlas atlas = new Atlas(0);
        String[] variants = new String[256];
        try (ObservedModelStore store = new ObservedModelStore(database, atlas)) {
            for (int i = 0; i < variants.length; i++) {
                variants[i] = BLOCK + "#" + UUID.randomUUID();
                ModelSnapshot snapshot = atlas.model();
                snapshot.vertices[0] = i;
                store.put(variants[i], i, snapshot);
                assertEquals(i, store.get(variants[i], i).vertices[0], 0);
            }
            ModelSnapshot replacement = atlas.model();
            replacement.vertices[0] = 1000;
            store.put(variants[7], 7, replacement);
            assertEquals(1000, store.get(variants[7], 7).vertices[0], 0);
        }
        try (ObservedModelStore store = new ObservedModelStore(database, new Atlas(64))) {
            for (int i = 0; i < variants.length; i++)
                assertEquals(i == 7 ? 1000 : i, store.get(variants[i], i).vertices[0], 0);
        }
        try (java.util.stream.Stream<Path> files = Files.list(database.resolve("observed-models"))) {
            assertEquals(2, files.count()); // data and writer lock
        }
    }

    @Test
    public void earlierIndividualAppearanceFilesRemainReadableUntilASuccessfulReplacement() throws Exception {
        Path database = temporary.getRoot()
            .toPath();
        String variant = BLOCK + "#" + UUID.randomUUID();
        UUID key = UUID.nameUUIDFromBytes((variant + "\t0").getBytes(StandardCharsets.UTF_8));
        Path legacy = Files.createDirectory(database.resolve("observed-models"))
            .resolve(key + ".model");
        try (DataOutputStream out = new DataOutputStream(Files.newOutputStream(legacy))) {
            out.writeInt(0x524d3101);
            out.writeUTF(variant);
            out.writeInt(0);
            out.writeBoolean(false);
            out.writeBoolean(true);
            out.writeByte(6);
            out.writeInt(0xffffff);
            out.writeShort(0);
            out.writeInt(0);
        }
        Atlas atlas = new Atlas(0);
        try (ObservedModelStore store = new ObservedModelStore(database, atlas)) {
            assertEquals(6, store.get(variant, 0).emission);
            store.put(variant, 0, atlas.model());
            assertEquals(4, store.get(variant, 0).emission);
        }
        try (ObservedModelStore store = new ObservedModelStore(database, atlas)) {
            assertEquals(4, store.get(variant, 0).emission);
        }
        assertTrue(Files.isRegularFile(legacy));
    }
}
