package net.rasanovum.roxy.legacy.bridge;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.TextureMap;
import net.minecraft.util.IIcon;

/** Saves one observed static tile model per state in each world's derived LOD cache. */
public final class ObservedModelStore {

    private static final int FORMAT = 0x524d3101;
    private static final int MATERIAL_FORMAT = 0x524d3102;
    private static final int MAX_QUADS = 4096;
    private final Path folder;
    private final Atlas atlas;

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
        this.atlas = atlas;
    }

    private Path file(String name, int meta) {
        String key = name + "\t" + meta;
        return folder.resolve(UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)) + ".model");
    }

    public ModelSnapshot get(String name, int meta) {
        Path path = file(name, meta);
        if (!Files.isRegularFile(path)) return null;
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(path)))) {
            int format = in.readInt();
            if (Files.size(path) > 4 * 1024 * 1024 || (format != FORMAT && format != MATERIAL_FORMAT)
                || !in.readUTF()
                    .equals(name)
                || in.readInt() != meta) return null;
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
                    if (format == MATERIAL_FORMAT) {
                        int flags = in.readInt();
                        if (flags < 0 || flags > LegacyVertexColour.MAX_METADATA) return null;
                        vertices[v + 5] = flags;
                    } else vertices[v + 5] = in.readUnsignedByte();
                }
            }
            if (in.read() != -1) return null;
            return new ModelSnapshot(vertices, false, leaves, translucent, emission, colour, colours);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    public void put(String name, int meta, ModelSnapshot model) {
        float[] vertices = model.vertices;
        if (model.fluid || vertices.length % 24 != 0
            || vertices.length / 24 > MAX_QUADS
            || model.biomeColours()
                .size() > 4096)
            return;
        Path temporary = null;
        try {
            // Keep ordinary models readable by older builds. Only material-coloured quads need the new width.
            int format = FORMAT;
            for (int i = 5; i < vertices.length; i += 6) {
                float flags = vertices[i];
                if (flags < 0 || flags > LegacyVertexColour.MAX_METADATA || flags != (int) flags) return;
                if (flags > 7) format = MATERIAL_FORMAT;
            }
            Files.createDirectories(folder);
            Path target = file(name, meta);
            temporary = Files.createTempFile(folder, "capture-", ".tmp");
            try (DataOutputStream out = new DataOutputStream(
                new BufferedOutputStream(Files.newOutputStream(temporary)))) {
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
                }
            }
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException | ReflectiveOperationException | RuntimeException | LinkageError e) {
            org.apache.logging.log4j.LogManager.getLogger("Roxy")
                .debug("Unable to save observed model {}", name, e);
        } finally {
            if (temporary != null) try {
                Files.deleteIfExists(temporary);
            } catch (IOException ignored) {}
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
