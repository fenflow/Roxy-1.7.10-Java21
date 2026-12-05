package net.rasanovum.roxy.legacy.bridge;

import static org.junit.Assert.*;

import java.io.RandomAccessFile;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class AppearanceModelFileTest {

    @Rule
    public TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void interruptedLastRecordDoesNotObscureTheEarlierBatchAndTheNextAppendRepairsTheTail() throws Exception {
        Path path = temporary.getRoot()
            .toPath()
            .resolve("appearances-v1.pack");
        UUID first = UUID.randomUUID(), last = UUID.randomUUID();
        byte[] old = { 1, 2, 3 }, lost = { 4, 5, 6 }, repaired = { 7, 8 };
        Map<UUID, byte[]> batch = new LinkedHashMap<UUID, byte[]>();
        batch.put(first, old);
        batch.put(last, lost);
        try (AppearanceModelFile store = new AppearanceModelFile(path)) {
            store.append(batch);
        }
        try (RandomAccessFile truncated = new RandomAccessFile(path.toFile(), "rw")) {
            truncated.setLength(truncated.length() - 1);
        }
        try (AppearanceModelFile store = new AppearanceModelFile(path)) {
            assertArrayEquals(old, store.get(first));
            assertNull(store.get(last));
            store.append(Collections.singletonMap(last, repaired));
        }
        try (AppearanceModelFile store = new AppearanceModelFile(path)) {
            assertArrayEquals(old, store.get(first));
            assertArrayEquals(repaired, store.get(last));
        }
    }

    @Test
    public void corruptReplacementIsIgnoredAndSubsequentRecordsSurvive() throws Exception {
        Path path = temporary.getRoot()
            .toPath()
            .resolve("appearances-v1.pack");
        UUID updated = UUID.randomUUID(), following = UUID.randomUUID();
        long damaged;
        try (AppearanceModelFile store = new AppearanceModelFile(path)) {
            store.append(Collections.singletonMap(updated, new byte[] { 1 }));
            store.append(Collections.singletonMap(updated, new byte[] { 2 }));
            damaged = java.nio.file.Files.size(path) - 1;
            store.append(Collections.singletonMap(following, new byte[] { 3 }));
        }
        try (RandomAccessFile corrupt = new RandomAccessFile(path.toFile(), "rw")) {
            corrupt.seek(damaged);
            corrupt.write(9);
        }
        try (AppearanceModelFile store = new AppearanceModelFile(path)) {
            assertArrayEquals(new byte[] { 1 }, store.get(updated));
            assertArrayEquals(new byte[] { 3 }, store.get(following));
        }
    }

    @Test
    public void replacingTheSameAppearanceCompactsObsoleteRecordsAndRetainsTheOtherKeys() throws Exception {
        Path path = temporary.getRoot()
            .toPath()
            .resolve("appearances-v1.pack");
        UUID updated = UUID.randomUUID(), other = UUID.randomUUID();
        byte[] latest = new byte[100];
        try (AppearanceModelFile store = new AppearanceModelFile(path, 1)) {
            store.append(Collections.singletonMap(other, new byte[] { 42 }));
            for (int i = 0; i < 15; i++) {
                latest[0] = (byte) i;
                store.append(Collections.singletonMap(updated, latest));
            }
        }
        assertTrue(java.nio.file.Files.size(path) < 512);
        try (AppearanceModelFile store = new AppearanceModelFile(path)) {
            assertArrayEquals(latest, store.get(updated));
            assertArrayEquals(new byte[] { 42 }, store.get(other));
        }
    }
}
