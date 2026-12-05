package net.rasanovum.roxy.legacy.bridge;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

import javax.imageio.ImageIO;

import net.minecraft.client.Minecraft;
import net.minecraft.init.Blocks;
import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.IIcon;
import net.minecraft.util.ResourceLocation;

/** Static LOD appearance for Botania's tile-rendered floating flowers. */
final class FloatingFlowerModel {

    private static final Class<?> FLOWER = findFlowerInterface();

    private FloatingFlowerModel() {}

    private static Class<?> findFlowerInterface() {
        try {
            return Class.forName(
                "vazkii.botania.common.block.decor.IFloatingFlower",
                false,
                FloatingFlowerModel.class.getClassLoader());
        } catch (ClassNotFoundException | LinkageError absent) {
            return null;
        }
    }

    static ModelSnapshot capture(TileEntity tile, int emission) {
        if (FLOWER == null || !FLOWER.isInstance(tile)) return null;
        try {
            // Botania's TESR gets the subtype-specific block-atlas sprite from this NBT-bearing stack.
            ItemStack stack = (ItemStack) FLOWER.getMethod("getDisplayStack")
                .invoke(tile);
            IIcon flower = stack == null ? null : stack.getIconIndex();
            if (!LegacyModelInputs.usable(flower)) return null;
            Method islandGetter = FLOWER.getMethod("getIslandType");
            Object island = islandGetter.invoke(tile);
            Class<?> type = islandGetter.getReturnType();
            ResourceLocation texture = (ResourceLocation) type.getMethod("getResource")
                .invoke(island);
            int colour = ((Number) type.getMethod("getColor")
                .invoke(island)).intValue();
            return geometry(
                flower,
                Blocks.dirt.getIcon(0, 0),
                Blocks.snow.getIcon(1, 0),
                islandColour(texture, colour),
                emission);
        } catch (InvocationTargetException wrapped) {
            if (wrapped.getCause() instanceof Error && !(wrapped.getCause() instanceof LinkageError))
                throw (Error) wrapped.getCause();
            return null;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            return null;
        }
    }

    private static int islandColour(ResourceLocation texture, int tint) {
        // The island model uses a separate texture. Sample its top face in the active resource pack.
        int rgb = 0x558855;
        try (InputStream stream = Minecraft.getMinecraft()
            .getResourceManager()
            .getResource(texture)
            .getInputStream()) {
            BufferedImage image = ImageIO.read(stream);
            if (image != null) rgb = image.getRGB(image.getWidth() * 3 / 64, image.getHeight() / 32);
        } catch (IOException ignored) {}
        int r = (rgb >> 16 & 255) * (tint >> 16 & 255) / 255;
        int g = (rgb >> 8 & 255) * (tint >> 8 & 255) / 255;
        int b = (rgb & 255) * (tint & 255) / 255;
        return r << 16 | g << 8 | b;
    }

    // Bottom and rim of the island, then the four ends of the two crossed flower planes.
    private static final float[][] POINTS = { { .35f, .09f, .35f }, { .65f, .09f, .35f }, { .65f, .09f, .65f },
        { .35f, .09f, .65f }, { .15f, .4f, .15f }, { .85f, .4f, .15f }, { .85f, .4f, .85f }, { .15f, .4f, .85f },
        { .25f, .4f, .5f }, { .75f, .4f, .5f }, { .75f, .9f, .5f }, { .25f, .9f, .5f }, { .5f, .4f, .25f },
        { .5f, .4f, .75f }, { .5f, .9f, .75f }, { .5f, .9f, .25f } };
    private static final int[][] FACES = { { 0, 1, 2, 3 }, { 7, 6, 5, 4 }, { 1, 0, 4, 5 }, { 3, 2, 6, 7 },
        { 0, 3, 7, 4 }, { 2, 1, 5, 6 }, { 8, 9, 10, 11 }, { 9, 8, 11, 10 }, { 12, 13, 14, 15 }, { 13, 12, 15, 14 } };

    static ModelSnapshot geometry(IIcon flower, IIcon soil, IIcon top, int colour, int emission) {
        float[] vertices = new float[FACES.length * 24];
        int offset = 0;
        for (int face = 0; face < FACES.length; face++) {
            boolean petal = face >= 6;
            IIcon icon = petal ? flower : face == 1 ? top : soil;
            for (int vertex = 0; vertex < 4; vertex++) {
                float[] p = POINTS[FACES[face][vertex]];
                vertices[offset++] = p[0];
                vertices[offset++] = p[1];
                vertices[offset++] = p[2];
                vertices[offset++] = vertex == 0 || vertex == 3 ? icon.getMinU() : icon.getMaxU();
                vertices[offset++] = vertex < 2 ? icon.getMaxV() : icon.getMinV();
                // All faces cut out alpha. Shade the soil, and apply the island tint to the top only.
                vertices[offset++] = petal ? 1 : face == 1 ? 7 : 3;
            }
        }
        return new ModelSnapshot(vertices, false, false, false, emission, colour);
    }
}
