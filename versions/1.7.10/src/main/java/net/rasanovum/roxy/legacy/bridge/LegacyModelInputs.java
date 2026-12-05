package net.rasanovum.roxy.legacy.bridge;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.minecraft.block.Block;
import net.minecraft.block.BlockLeavesBase;
import net.minecraft.block.material.Material;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.EntityRenderer;
import net.minecraft.client.renderer.RenderBlocks;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.client.renderer.texture.TextureMap;
import net.minecraft.init.Blocks;
import net.minecraft.item.Item;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.IIcon;
import net.minecraft.world.IBlockAccess;
import net.minecraft.world.biome.BiomeGenBase;
import net.minecraftforge.common.util.ForgeDirection;

/** Captures actual legacy renderer geometry on the client thread, before asynchronous Voxy baking. */
public final class LegacyModelInputs {

    private static final ModelCaptureCache<ModelSnapshot> MODELS = new ModelCaptureCache<ModelSnapshot>();
    private static final Set<String> upgradedModels = new HashSet<String>();

    private LegacyModelInputs() {}

    public static void clear() {
        MODELS.clear();
        upgradedModels.clear();
    }

    public static int fallbackCount() {
        return MODELS.fallbackCount();
    }

    public static ModelSnapshot get(String name, int metadata) {
        return get(name, metadata, "");
    }

    public static ModelSnapshot get(String name, int metadata, String appearance) {
        if (name.equals("minecraft:air")) return new ModelSnapshot(new float[0], false, false, false, 0, 0xffffff);
        ModelSnapshot result = MODELS.get(modelName(name, appearance) + ":" + metadata);
        if (result == null) throw new IllegalStateException(
            "Model has not been captured on the client thread: " + name + ":" + metadata);
        return result;
    }

    public static int atlasTexture() {
        return Minecraft.getMinecraft()
            .getTextureManager()
            .getTexture(TextureMap.locationBlocksTexture)
            .getGlTextureId();
    }

    public static int lightmapTexture() {
        DynamicTexture texture = cpw.mods.fml.common.ObfuscationReflectionHelper.getPrivateValue(
            EntityRenderer.class,
            Minecraft.getMinecraft().entityRenderer,
            "lightmapTexture",
            "field_78513_d");
        return texture.getGlTextureId();
    }

    public static ModelSnapshot capture(final Block block, final int metadata) throws Exception {
        String name = Block.blockRegistry.getNameForObject(block);
        String key = name + ":" + metadata;
        // Restored Voxy mappings contain no tile entity. Do not ask mod renderers to draw one here.
        if (needsTile(block, metadata)) {
            ModelSnapshot model = MODELS.get(key);
            if (model == null) {
                model = fallback(block, metadata, null, 0, 0, 0);
                MODELS.remember(key, model);
            }
            return model;
        }
        return capture(key, block, metadata, null, 0, 64, 0);
    }

    public static boolean needsTile(Block block, int metadata) {
        try {
            return block.hasTileEntity(metadata);
        } catch (RuntimeException | LinkageError ignored) {
            return false;
        }
    }

    public static boolean hasObservation(String name, int metadata) {
        return MODELS.get(name + ":" + metadata + ":observed") != null;
    }

    /** Only a model already offered to Voxy as a static approximation needs a second bake ID. */
    public static boolean needsNewBake(String name, int metadata) {
        return upgradedModels.contains(name + ":" + metadata);
    }

    public static void captureObserved(Block block, int metadata, IBlockAccess world, int x, int y, int z,
        ObservedModelStore store) throws Exception {
        String name = Block.blockRegistry.getNameForObject(block);
        captureObserved(name, block, metadata, world, x, y, z, store);
    }

    public static String modelName(String name, String appearance) {
        return appearance.isEmpty() ? name : name + "#" + appearance;
    }

    public static void captureObserved(String name, Block block, int metadata, IBlockAccess world, int x, int y, int z,
        ObservedModelStore store) throws Exception {
        String key = name + ":" + metadata;
        if (hasObservation(name, metadata)) return;
        if (MODELS.get(key) != null) upgradedModels.add(key);
        ModelSnapshot model = capture(key + ":observed", block, metadata, world, x, y, z);
        // A connected sprite can occur in many biomes. Keep the ordinary model's tint table
        // so whichever biome was observed first doesn't colour every instance of that sprite.
        if (!needsTile(block, metadata) && ConnectedTextures.applies(block, metadata)) {
            ModelSnapshot base = capture(block, metadata);
            if (!base.biomeColours()
                .isEmpty())
                model = new ModelSnapshot(
                    model.vertices,
                    model.fluid,
                    model.leaves,
                    model.translucent,
                    model.emission,
                    base.colour,
                    base.biomeColours(),
                    model.fluidFaces);
        }
        MODELS.remember(key, model);
        store.put(name, metadata, model);
    }

    private static ModelSnapshot capture(String modelKey, Block block, int metadata, IBlockAccess world, int x, int y,
        int z) throws Exception {
        return MODELS.capture(
            modelKey,
            () -> captureModel(block, metadata, world, x, y, z),
            () -> fallback(block, metadata, world, x, y, z),
            (key, error) -> {
                if (MODELS.fallbackCount() <= 32) org.apache.logging.log4j.LogManager.getLogger("Roxy")
                    .warn(
                        "Using a static texture fallback for model {}. Terrain capture continues; model callback failed",
                        key,
                        error);
            });
    }

    /** Keep the persisted key even if the current registry removed or aliased its block. */
    public static void captureCached(String name, int metadata) throws Exception {
        captureCached(name, metadata, null);
    }

    public static void captureCached(String name, int metadata, ObservedModelStore store) throws Exception {
        captureCached(name, metadata, "", store);
    }

    public static void captureCached(String name, int metadata, String appearance, ObservedModelStore store)
        throws Exception {
        String modelName = modelName(name, appearance);
        String key = modelName + ":" + metadata;
        if (MODELS.get(key) != null) return;
        Block block = (Block) Block.blockRegistry.getObject(name);
        ModelSnapshot snapshot;
        if (block == null || block == Blocks.air) {
            snapshot = MODELS.get("minecraft:stone:0");
            if (snapshot == null) snapshot = capture(Blocks.stone, 0);
            org.apache.logging.log4j.LogManager.getLogger("Roxy")
                .warn("Cached block {}:{} is unavailable; using stone for its saved terrain", name, metadata);
        } else {
            snapshot = store == null || (appearance.isEmpty() && !needsTile(block, metadata)) ? null
                : store.get(modelName, metadata);
            if (snapshot == null) snapshot = capture(block, metadata);
            else MODELS.remember(key + ":observed", snapshot);
        }
        MODELS.remember(key, snapshot);
    }

    private static ModelSnapshot captureModel(final Block block, final int metadata, IBlockAccess world, int wx, int wy,
        int wz) throws Exception {
        Class<?> manager = Class.forName("com.gtnewhorizon.gtnhlib.client.renderer.TessellatorManager");
        if ((Boolean) manager.getMethod("isCurrentlyCapturing")
            .invoke(null)) throw new IllegalStateException("Nested model capture");
        final BiomeGenBase[] colourBiome = { BiomeGenBase.plains };
        final boolean fluid = block.getMaterial()
            .isLiquid();
        final int[] fluidFace = { -1 };
        final IBlockAccess access = world != null ? world : new IBlockAccess() {

            public Block getBlock(int x, int y, int z) {
                if (fluidFace[0] >= 0) {
                    ForgeDirection direction = ForgeDirection.getOrientation(fluidFace[0]);
                    int outward = x * direction.offsetX + (y - 64) * direction.offsetY + z * direction.offsetZ;
                    return outward >= 1 ? Blocks.air : block;
                }
                return x == 0 && y == 64 && z == 0 ? block : Blocks.air;
            }

            public TileEntity getTileEntity(int x, int y, int z) {
                return null;
            }

            public int getLightBrightnessForSkyBlocks(int x, int y, int z, int light) {
                return 0xf000f0;
            }

            public int getBlockMetadata(int x, int y, int z) {
                return getBlock(x, y, z) == block ? metadata : 0;
            }

            public boolean isAirBlock(int x, int y, int z) {
                return getBlock(x, y, z) == Blocks.air;
            }

            public BiomeGenBase getBiomeGenForCoords(int x, int z) {
                return colourBiome[0];
            }

            public int getHeight() {
                return 256;
            }

            public boolean extendedLevelsInChunkCache() {
                return false;
            }

            public int isBlockProvidingPowerTo(int x, int y, int z, int side) {
                return 0;
            }

            public boolean isSideSolid(int x, int y, int z, ForgeDirection side, boolean fallback) {
                return getBlock(x, y, z).isOpaqueCube();
            }
        };
        int colour = colour(block, metadata, access, wx, wy, wz);
        try {
            float[][] fluidFaces = fluid ? new float[6][] : null;
            float[] vertices;
            if (fluid) {
                for (int face = 0; face < 6; face++) {
                    fluidFace[0] = face;
                    fluidFaces[face] = geometry(manager, access, block, colour, false, wx, wy, wz);
                }
                vertices = fluidFaces[1];
                fluidFace[0] = -1;
            } else {
                boolean cullConnectedFaces = world != null && ConnectedTextures.applies(block, metadata)
                    && !ConnectedTextures.forceAllFaces(block);
                vertices = geometry(manager, access, block, colour, !cullConnectedFaces, wx, wy, wz);
            }
            if (world != null && vertices.length == 0
                && !(ConnectedTextures.applies(block, metadata) && !ConnectedTextures.forceAllFaces(block)
                    && ConnectedTextures.fullyHidden(block, access, wx, wy, wz))) {
                // Tile-special renderers can draw separately from RenderBlocks.
                int light = emission(block, world, wx, wy, wz);
                ModelSnapshot flower = FloatingFlowerModel.capture(world.getTileEntity(wx, wy, wz), light);
                if (flower != null) return flower;
                return fallback(block, metadata, world, wx, wy, wz);
            }
            Map<Integer, Integer> colours = new HashMap<Integer, Integer>();
            if (world == null) for (BiomeGenBase biome : BiomeGenBase.getBiomeGenArray()) {
                if (biome == null) continue;
                colourBiome[0] = biome;
                int value = colour(block, metadata, access, wx, wy, wz);
                if (value != colour) colours.put(biome.biomeID, value);
            }
            ModelSnapshot result = new ModelSnapshot(
                vertices,
                fluid,
                block instanceof BlockLeavesBase,
                block.getRenderBlockPass() == 1,
                emission(block, access, wx, wy, wz),
                colour,
                colours,
                fluidFaces);
            return result;
        } finally {
            manager.getMethod("cleanup")
                .invoke(null);
        }
    }

    private static int colour(Block block, int metadata, IBlockAccess world, int x, int y, int z) {
        if (world != null) try {
            return block.colorMultiplier(world, x, y, z) & 0xffffff;
        } catch (RuntimeException | LinkageError ignored) {}
        try {
            return block.getRenderColor(metadata) & 0xffffff;
        } catch (RuntimeException | LinkageError ignored) {
            return 0xffffff;
        }
    }

    private static int emission(Block block, IBlockAccess world, int x, int y, int z) {
        if (world != null) try {
            return block.getLightValue(world, x, y, z) & 15;
        } catch (RuntimeException | LinkageError ignored) {}
        try {
            return block.getLightValue() & 15;
        } catch (RuntimeException | LinkageError ignored) {
            return 0;
        }
    }

    static boolean usable(IIcon icon) {
        if (icon == null) return false;
        String name = icon.getIconName();
        return name != null && !name.isEmpty()
            && !name.equals("missingno")
            && !name.equals("minecraft:missingno")
            && !name.startsWith("angelica:error_block_");
    }

    private static IIcon errorSprite(TextureMap atlas, String name) {
        IIcon sprite = atlas.getAtlasSprite(name);
        // getAtlasSprite returns missingno when a host version does not provide this sprite.
        return sprite != null && name.equals(sprite.getIconName()) ? sprite : null;
    }

    static boolean usesSprite(float[] vertices, int start, IIcon sprite) {
        if (sprite == null) return false;
        for (int offset = start; offset < start + 24; offset += 6) {
            float u = vertices[offset + 3], v = vertices[offset + 4];
            if (u < sprite.getMinU() || u > sprite.getMaxU() || v < sprite.getMinV() || v > sprite.getMaxV())
                return false;
        }
        return true;
    }

    private static IIcon faceIcon(Block block, int metadata, IBlockAccess world, int x, int y, int z, int face) {
        if (world != null) try {
            IIcon icon = block.getIcon(world, x, y, z, face);
            if (usable(icon)) return icon;
        } catch (RuntimeException | LinkageError ignored) {}
        try {
            IIcon icon = block.getIcon(face, metadata);
            if (usable(icon)) return icon;
        } catch (RuntimeException | LinkageError ignored) {}
        return null;
    }

    /** Resolve a TESR-only block's inventory sprite on the block atlas before approximating its material. */
    private static IIcon representativeIcon(Block block, int metadata) {
        try {
            Item item = Item.getItemFromBlock(block);
            if (item != null) {
                IIcon itemIcon = item.getIconFromDamage(metadata);
                if (usable(itemIcon)) {
                    IIcon atlasIcon = Minecraft.getMinecraft()
                        .getTextureMapBlocks()
                        .getAtlasSprite(itemIcon.getIconName());
                    if (usable(atlasIcon)) return atlasIcon;
                }
            }
        } catch (RuntimeException | LinkageError ignored) {}
        Material material = block.getMaterial();
        Block representative = Blocks.stone;
        if (material == Material.iron || material == Material.anvil) representative = Blocks.iron_block;
        else if (material == Material.wood) representative = Blocks.planks;
        else if (material == Material.grass) representative = Blocks.grass;
        else if (material == Material.ground) representative = Blocks.dirt;
        else if (material == Material.leaves || material == Material.plants || material == Material.vine)
            representative = Blocks.leaves;
        else if (material == Material.glass || material == Material.ice) representative = Blocks.glass;
        return representative.getIcon(1, 0);
    }

    static ModelSnapshot fallback(Block block, int metadata, IBlockAccess world, int x, int y, int z) {
        int[][] faces = { { 0, 0, 0, 1, 0, 0, 1, 0, 1, 0, 0, 1 }, { 0, 1, 1, 1, 1, 1, 1, 1, 0, 0, 1, 0 },
            { 1, 0, 0, 0, 0, 0, 0, 1, 0, 1, 1, 0 }, { 0, 0, 1, 1, 0, 1, 1, 1, 1, 0, 1, 1 },
            { 0, 0, 0, 0, 0, 1, 0, 1, 1, 0, 1, 0 }, { 1, 0, 1, 1, 0, 0, 1, 1, 0, 1, 1, 1 } };
        float[] vertices = new float[144];
        IIcon[] icons = new IIcon[6];
        IIcon first = null;
        for (int face = 0; face < 6; face++) {
            icons[face] = faceIcon(block, metadata, world, x, y, z, face);
            if (first == null) first = icons[face];
        }
        if (first == null) first = representativeIcon(block, metadata);
        int tint = colour(block, metadata, world, x, y, z);
        float[] min = { (float) block.getBlockBoundsMinX(), (float) block.getBlockBoundsMinY(),
            (float) block.getBlockBoundsMinZ() };
        float[] max = { (float) block.getBlockBoundsMaxX(), (float) block.getBlockBoundsMaxY(),
            (float) block.getBlockBoundsMaxZ() };
        for (int face = 0; face < 6; face++) {
            IIcon icon = icons[face] == null ? first : icons[face];
            for (int v = 0; v < 4; v++) {
                int offset = face * 24 + v * 6;
                for (int axis = 0; axis < 3; axis++)
                    vertices[offset + axis] = faces[face][v * 3 + axis] == 0 ? min[axis] : max[axis];
                vertices[offset + 3] = v == 0 || v == 3 ? icon.getMinU() : icon.getMaxU();
                vertices[offset + 4] = v < 2 ? icon.getMaxV() : icon.getMinV();
                vertices[offset + 5] = tint == 0xffffff ? 3 : 7;
            }
        }
        boolean translucent = false;
        try {
            translucent = block.getRenderBlockPass() == 1;
        } catch (RuntimeException | LinkageError ignored) {}
        return new ModelSnapshot(
            vertices,
            false,
            block instanceof BlockLeavesBase,
            translucent,
            emission(block, world, x, y, z),
            tint);
    }

    private static float[] geometry(Class<?> manager, IBlockAccess access, Block block, int colour, boolean allFaces,
        int x, int y, int z) throws Exception {
        try (ModelCaptureSession capture = new ModelCaptureSession(manager)) {
            Tessellator tess = capture.tessellator;
            tess.startDrawingQuads();
            tess.setTranslation(-x, -y, -z);
            RenderBlocks renderer = new RenderBlocks(access);
            renderer.renderAllFaces = allFaces;
            renderer.renderBlockByRenderType(block, x, y, z);
            List<?> quads = capture.finish();
            Class<?> view = Class.forName("com.gtnewhorizon.gtnhlib.client.renderer.cel.model.quad.ModelQuadView");
            Method[] values = { view.getMethod("getX", int.class), view.getMethod("getY", int.class),
                view.getMethod("getZ", int.class), view.getMethod("getTexU", int.class),
                view.getMethod("getTexV", int.class) };
            float[] vertices = new float[quads.size() * 24];
            int cursor = 0;
            TextureMap atlas = Minecraft.getMinecraft()
                .getTextureMapBlocks();
            IIcon nullTileError = errorSprite(atlas, "angelica:error_block_0");
            IIcon badIndexError = errorSprite(atlas, "angelica:error_block_1");
            boolean materialColours = colour == 0xffffff
                && VisualConnections.usesMaterialColours(block, access, x, y, z);
            for (Object quad : quads) {
                boolean shade = (Boolean) view.getMethod("hasDirectionalShading")
                    .invoke(quad);
                int vertexColour = ((Number) view.getMethod("getColor", int.class)
                    .invoke(quad, 0)).intValue();
                // Standard RenderBlocks cubes and liquids always use directional lighting. Some
                // Angelica capture paths normalize their vertex colours and omit the quad flag.
                shade |= block.getRenderType() == 0 || block.getMaterial()
                    .isLiquid() || LegacyVertexColour.hasDirectionalShade(vertexColour, colour);
                int flags = LegacyVertexColour.metadata(vertexColour, colour, shade, materialColours);
                for (int vertex = 0; vertex < 4; vertex++) {
                    for (Method value : values) vertices[cursor++] = ((Number) value.invoke(quad, vertex)).floatValue();
                    // Legacy solid renderers also emit alpha-cutout overlays (notably grass sides).
                    vertices[cursor++] = flags;
                }
                // A nested RenderBlocks can emit Angelica's error cube while returning normally.
                // Discard the partial model before Voxy samples either of those sprites.
                if (usesSprite(vertices, cursor - 24, nullTileError)
                    || usesSprite(vertices, cursor - 24, badIndexError))
                    throw new IllegalStateException("Custom renderer drew Angelica's error block");
            }
            return vertices;
        }
    }
}
