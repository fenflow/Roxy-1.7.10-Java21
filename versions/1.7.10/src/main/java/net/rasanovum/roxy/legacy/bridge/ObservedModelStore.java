package net.rasanovum.roxy.legacy.bridge;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.TextureMap;
import net.minecraft.util.IIcon;

/** Saves one observed static tile model per state in each world's derived LOD cache. */
public final class ObservedModelStore implements AutoCloseable {

    private static final int FORMAT = 0x524d3101;
    private static final int MATERIAL_FORMAT = 0x524d3102;
    private static final int MAX_QUADS = 4096;
    static final int MAX_FILE_BYTES = 4 * 1024 * 1024;
    private static final int MAX_PENDING_BYTES = 32 * 1024 * 1024;
    private final Path folder;
    private final AppearanceModelFile appearances;
    private final Atlas atlas;
    private final Map<UUID, Write> pending = new HashMap<UUID, Write>();
    private final LinkedHashMap<UUID, Write> queue = new LinkedHashMap<UUID, Write>();
    private final ExecutorService writer = Executors.newSingleThreadExecutor(job -> {
        Thread thread = new Thread(job, "Roxy model cache writer");
        thread.setDaemon(true);
        return thread;
    });
    private int pendingBytes;
    private boolean directoryReady, draining;

    private static final class Write {

        final UUID key;
        final byte[] data;
        final boolean appearance;

        Write(UUID key, byte[] data, boolean appearance) {
            this.key = key;
            this.data = data;
            this.appearance = appearance;
        }

        int cost() {
            return data.length + 256;
        }
    }

    interface Atlas {

        IIcon find(float u, float v) throws ReflectiveOperationException;

        IIcon named(String name);
    }

    public ObservedModelStore(Path database) {
        this(database, new Atlas() {

            private Method findSprite;

            public IIcon find(float u, float v) throws ReflectiveOperationException {
                TextureMap map = Minecraft.getMinecraft()
                    .getTextureMapBlocks();
                if (findSprite == null) findSprite = map.getClass()
                    .getMethod("celeritas$findFromUV", float.class, float.class);
                try {
                    return (IIcon) findSprite.invoke(map, u, v);
                } catch (InvocationTargetException failure) {
                    if (failure.getCause() instanceof Error) throw (Error) failure.getCause();
                    throw failure;
                }
            }

            public IIcon named(String name) {
                return Minecraft.getMinecraft()
                    .getTextureMapBlocks()
                    .getAtlasSprite(name);
            }
        });
    }

    ObservedModelStore(Path database, Atlas atlas) {
        this.folder = database.resolve("observed-models");
        this.appearances = new AppearanceModelFile(folder.resolve("appearances-v1.pack"));
        this.atlas = atlas;
    }

    private static UUID key(String name, int meta) {
        String key = name + "\t" + meta;
        return UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8));
    }

    private static boolean appearance(String name) {
        int separator = name.length() - 37;
        return separator > 0 && name.charAt(separator) == '#';
    }

    public ModelSnapshot get(String name, int meta) {
        return get(name, meta, false);
    }

    ModelSnapshot get(String name, int meta, boolean standardShade) {
        UUID key = key(name, meta);
        byte[] bytes;
        synchronized (pending) {
            Write queued = pending.get(key);
            bytes = queued == null ? null : queued.data;
        }
        if (bytes == null && appearance(name)) try {
            bytes = appearances.get(key);
        } catch (IOException | RuntimeException unreadable) {
            // An older individual snapshot can still restore this appearance.
        }
        try (InputStream source = bytes == null ? open(folder.resolve(key + ".model"))
            : new ByteArrayInputStream(bytes)) {
            if (source == null) return null;
            DataInputStream in = new DataInputStream(source);
            int format = in.readInt();
            if ((format != FORMAT && format != MATERIAL_FORMAT) || !in.readUTF()
                .equals(name) || in.readInt() != meta) return null;
            boolean leaves = in.readBoolean(), translucent = in.readBoolean();
            int emission = in.readUnsignedByte(), colour = in.readInt();
            int count = in.readUnsignedShort();
            if (count > 4096 || emission > 15) return null;
            Map<Integer, Integer> colours = new HashMap<Integer, Integer>();
            for (int i = 0; i < count; i++) colours.put(in.readInt(), in.readInt());
            int quads = in.readInt();
            if (quads < 0 || quads > MAX_QUADS) return null;
            float[] vertices = new float[quads * 24];
            for (int q = 0; q < vertices.length; q += 24) {
                String sprite = in.readUTF();
                IIcon icon = atlas.named(sprite);
                if (!LegacyModelInputs.usable(icon) || !sprite.equals(icon.getIconName())) return null;
                for (int v = q; v < q + 24; v += 6) {
                    for (int axis = 0; axis < 3; axis++) vertices[v + axis] = finite(in.readFloat());
                    vertices[v + 3] = icon.getMinU() + finite(in.readFloat()) * (icon.getMaxU() - icon.getMinU());
                    vertices[v + 4] = icon.getMinV() + finite(in.readFloat()) * (icon.getMaxV() - icon.getMinV());
                    int flags = format == MATERIAL_FORMAT ? in.readInt() : in.readUnsignedByte();
                    if (flags < 0 || flags > LegacyVertexColour.MAX_METADATA) return null;
                    // Older snapshots inferred this bit from the lighting at their first location.
                    vertices[v + 5] = standardShade ? flags | LegacyVertexColour.DIRECTIONAL_SHADE : flags;
                }
            }
            if (in.read() != -1) return null;
            return new ModelSnapshot(vertices, false, leaves, translucent, emission, colour, colours);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static InputStream open(Path path) throws IOException {
        if (!Files.isRegularFile(path) || Files.size(path) > MAX_FILE_BYTES) return null;
        return new BufferedInputStream(Files.newInputStream(path));
    }

    public void put(String name, int meta, ModelSnapshot model) {
        float[] vertices = model.vertices;
        if (model.fluid || vertices.length % 24 != 0
            || vertices.length / 24 > MAX_QUADS
            || model.biomeColours()
                .size() > 4096)
            return;
        try {
            // Keep ordinary models readable by older builds. Only material-coloured quads need the new width.
            int format = FORMAT;
            for (int i = 5; i < vertices.length; i += 6) {
                float flags = vertices[i];
                if (flags < 0 || flags > LegacyVertexColour.MAX_METADATA || flags != (int) flags) return;
                if (flags > 7) format = MATERIAL_FORMAT;
            }
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(Math.max(128, vertices.length * 4));
            try (DataOutputStream out = new DataOutputStream(bytes)) {
                out.writeInt(format);
                out.writeUTF(name);
                out.writeInt(meta);
                out.writeBoolean(model.leaves);
                out.writeBoolean(model.translucent);
                out.writeByte(model.emission);
                out.writeInt(model.colour);
                out.writeShort(
                    model.biomeColours()
                        .size());
                for (Map.Entry<Integer, Integer> entry : model.biomeColours()
                    .entrySet()) {
                    out.writeInt(entry.getKey());
                    out.writeInt(entry.getValue());
                }
                out.writeInt(vertices.length / 24);
                for (int q = 0; q < vertices.length; q += 24) {
                    float u = 0, v = 0;
                    for (int i = q; i < q + 24; i += 6) {
                        u += vertices[i + 3];
                        v += vertices[i + 4];
                    }
                    IIcon icon = atlas.find(u * 0.25f, v * 0.25f);
                    if (!LegacyModelInputs.usable(icon)) return;
                    out.writeUTF(icon.getIconName());
                    for (int i = q; i < q + 24; i += 6) {
                        for (int axis = 0; axis < 3; axis++) out.writeFloat(finite(vertices[i + axis]));
                        out.writeFloat(relative(vertices[i + 3], icon.getMinU(), icon.getMaxU()));
                        out.writeFloat(relative(vertices[i + 4], icon.getMinV(), icon.getMaxV()));
                        if (format == MATERIAL_FORMAT) out.writeInt((int) vertices[i + 5]);
                        else out.writeByte((int) vertices[i + 5]);
                    }
                    if (bytes.size() > MAX_FILE_BYTES) return;
                }
            }
            if (bytes.size() <= MAX_FILE_BYTES)
                enqueue(new Write(key(name, meta), bytes.toByteArray(), appearance(name)));
        } catch (IOException | ReflectiveOperationException | RuntimeException | LinkageError e) {
            org.apache.logging.log4j.LogManager.getLogger("Roxy")
                .debug("Unable to save observed model {}", name, e);
        }
    }

    /** Only fully encoded bytes cross into the writer. The Minecraft atlas stays on the client thread. */
    private void enqueue(Write write) {
        synchronized (pending) {
            while (pendingBytes + write.cost() > MAX_PENDING_BYTES && !writer.isShutdown()) {
                try {
                    pending.wait();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread()
                        .interrupt();
                    throw new IllegalStateException("Interrupted while queuing a model", interrupted);
                }
            }
            if (writer.isShutdown()) throw new IllegalStateException("Model cache is closed");
            pending.put(write.key, write);
            Write replaced = queue.put(write.key, write);
            if (replaced != null) pendingBytes -= replaced.cost();
            pendingBytes += write.cost();
            if (!draining) {
                draining = true;
                writer.execute(this::drain);
            }
        }
    }

    private void drain() {
        while (true) {
            List<Write> batch = new ArrayList<Write>();
            synchronized (pending) {
                if (queue.isEmpty()) {
                    draining = false;
                    return;
                }
                Iterator<Write> items = queue.values()
                    .iterator();
                int bytes = 0;
                while (items.hasNext() && batch.size() < 128 && bytes < 1024 * 1024) {
                    Write item = items.next();
                    batch.add(item);
                    bytes += item.cost();
                    items.remove();
                }
            }
            try {
                Map<UUID, byte[]> grouped = new LinkedHashMap<UUID, byte[]>();
                for (Write item : batch) {
                    if (item.appearance) grouped.put(item.key, item.data);
                    else retry(() -> write(folder.resolve(item.key + ".model"), item.data));
                }
                if (!grouped.isEmpty()) retry(() -> appearances.append(grouped));
            } finally {
                synchronized (pending) {
                    for (Write item : batch) {
                        pending.remove(item.key, item);
                        pendingBytes -= item.cost();
                    }
                    pending.notifyAll();
                }
            }
        }
    }

    private interface DiskWrite {

        void run() throws IOException;
    }

    private void retry(DiskWrite operation) {
        for (int attempt = 0; attempt < 2; attempt++) try {
            operation.run();
            return;
        } catch (IOException | RuntimeException failure) {
            directoryReady = false;
            if (attempt == 1) org.apache.logging.log4j.LogManager.getLogger("Roxy")
                .warn("Unable to persist observed model cache", failure);
        }
    }

    // Pause new section captures before the hard queue limit so storage backpressure normally
    // delays LOD ingestion without pausing gameplay.
    public boolean hasWriteCapacity() {
        synchronized (pending) {
            return pendingBytes < MAX_PENDING_BYTES / 2;
        }
    }

    private void write(Path target, byte[] data) throws IOException {
        if (!directoryReady) {
            Files.createDirectories(folder);
            directoryReady = true;
        }
        Path temporary = Files.createTempFile(folder, "capture-", ".tmp");
        try {
            Files.write(temporary, data);
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
            temporary = null;
        } finally {
            if (temporary != null) Files.deleteIfExists(temporary);
        }
    }

    @Override
    public void close() {
        synchronized (pending) {
            writer.shutdown();
            pending.notifyAll();
        }
        boolean interrupted = false;
        while (!writer.isTerminated()) try {
            writer.awaitTermination(1, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            interrupted = true;
        }
        try {
            appearances.close();
        } catch (IOException failure) {
            org.apache.logging.log4j.LogManager.getLogger("Roxy")
                .warn("Unable to flush appearance models", failure);
        } finally {
            if (interrupted) Thread.currentThread()
                .interrupt();
        }
    }

    private static float finite(float value) throws IOException {
        if (!Float.isFinite(value)) throw new IOException("Invalid model coordinate");
        return value;
    }

    private static float relative(float value, float min, float max) throws IOException {
        float local = finite((value - min) / (max - min));
        // RenderBlocks sometimes emits an exact pixel edge just outside a sprite's inset UVs.
        if (local < -0.01f || local > 1.01f) throw new IOException("Quad spans multiple atlas sprites");
        return local;
    }
}
