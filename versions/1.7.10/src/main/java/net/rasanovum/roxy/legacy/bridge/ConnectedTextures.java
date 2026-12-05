package net.rasanovum.roxy.legacy.bridge;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

import net.minecraft.block.Block;
import net.minecraft.block.material.Material;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.util.IIcon;
import net.minecraft.world.IBlockAccess;
import net.minecraftforge.common.util.ForgeDirection;

import com.google.common.hash.Hasher;
import com.google.common.hash.Hashing;

import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;

/** Identifies the texture selection of the installed renderers before a live model is captured. Client thread only. */
public final class ConnectedTextures {

    private static final int PACK = 1, CHISEL_ICONS = 2, CHISEL_QUADRANTS = 4, EXTRA_UTILITIES = 8, FUSED_QUARTZ = 16;
    // Stored alongside the texture modes, but never used in an appearance signature.
    private static final int STANDARD_CHISEL_CUBE = 32;
    private static final Map<Block, Modes> modes = new IdentityHashMap<Block, Modes>();
    private static Block lastBlock;
    private static Modes lastModes;
    private static final Map<IIcon, int[]> subTextures = new IdentityHashMap<IIcon, int[]>();
    private static final Class<?> chiselBlock = optional("team.chisel.ctmlib.ICTMBlock");
    private static final Class<?> carvable = optional("team.chisel.block.BlockCarvable");
    private static final Class<?> chiselFacade = optional("com.cricketcraft.chisel.api.IFacade");
    private static final Class<?> chiselConnectable = optional("com.cricketcraft.chisel.api.IConnectable");
    private static final Class<?> virtualIcon = optional("team.chisel.ctmlib.TextureSubmap$TextureVirtual");
    private static final Class<?> variation = optional("com.cricketcraft.chisel.api.carving.IVariationInfo");
    private static final Class<?> extraIcon = optional("com.rwtema.extrautils.block.IconConnectedTexture");
    private static final Class<?> fusedQuartz = optional("crazypants.enderio.material.BlockFusedQuartz");
    private static PackRules pack;
    private static Quartz quartz;
    private static Method chiselIndices;
    private static Field disableObscuredFaces;
    private static Object chisel;
    private static final int[] chiselKeys = new int[2048];
    private static final int[][] chiselQuads = new int[chiselKeys.length][];
    private static final String[] spriteNames = new String[512];
    private static final byte[][] encodedNames = new byte[spriteNames.length][];
    private static Field parentIcon;

    private ConnectedTextures() {}

    public static void clear() {
        modes.clear();
        lastBlock = null;
        lastModes = null;
        subTextures.clear();
        Arrays.fill(chiselQuads, null);
        Arrays.fill(spriteNames, null);
        Arrays.fill(encodedNames, null);
        pack = null;
        quartz = null;
    }

    private static Class<?> optional(String name) {
        try {
            return Class.forName(name, false, ConnectedTextures.class.getClassLoader());
        } catch (ClassNotFoundException | LinkageError absent) {
            return null;
        }
    }

    public static boolean applies(Block block, int metadata) {
        return mode(block, metadata) != 0;
    }

    static boolean isStandardChiselCube(Block block, int metadata) {
        return block.getClass() == carvable && (traits(block, metadata) & STANDARD_CHISEL_CUBE) != 0;
    }

    /** Internal glass faces remain culled even when two adjoining variants receive different Voxy IDs. */
    public static boolean forceAllFaces(Block block) {
        try {
            return block.getMaterial() != Material.glass && block.isOpaqueCube() && block.getRenderBlockPass() == 0;
        } catch (RuntimeException | LinkageError ignored) {
            return false;
        }
    }

    public static boolean fullyHidden(Block block, IBlockAccess world, int x, int y, int z) {
        try {
            return visibleFaces(block, world, x, y, z) == 0;
        } catch (RuntimeException | LinkageError ignored) {
            return false;
        }
    }

    private static int visibleFaces(Block block, IBlockAccess world, int x, int y, int z) {
        int mask = 0;
        for (ForgeDirection side : ForgeDirection.VALID_DIRECTIONS) {
            if (block.shouldSideBeRendered(world, x + side.offsetX, y + side.offsetY, z + side.offsetZ, side.ordinal()))
                mask |= 1 << side.ordinal();
        }
        return mask;
    }

    private static final class Modes {

        final int[] common = new int[16];
        Int2IntOpenHashMap extended;
    }

    private static int mode(Block block, int meta) {
        return traits(block, meta) & ~STANDARD_CHISEL_CUBE;
    }

    private static int traits(Block block, int meta) {
        Modes values = lastModes;
        if (lastBlock != block) {
            values = modes.get(block);
            if (values == null) modes.put(block, values = new Modes());
            lastModes = values;
            lastBlock = block;
        }
        boolean common = (meta & ~15) == 0;
        int cached = common ? values.common[meta] : values.extended == null ? 0 : values.extended.get(meta);
        if (cached != 0) return cached - 1;
        if (pack == null) pack = new PackRules();
        int mode = pack.blocks.containsKey(block) ? PACK : 0;
        try {
            if (fusedQuartz != null && fusedQuartz.isInstance(block)) mode |= FUSED_QUARTZ;
            if (chiselBlock != null && chiselBlock.isInstance(block)) {
                Object manager = chiselBlock.getMethod("getManager", int.class)
                    .invoke(block, meta);
                String type = variation != null && variation.isInstance(manager) ? String.valueOf(
                    variation.getMethod("getType")
                        .invoke(manager))
                    : "CUSTOM";
                if (type.equals("CUSTOM") || type.equals("CTMX")) mode |= CHISEL_QUADRANTS | CHISEL_ICONS;
                else if (!(type.equals("NORMAL") || type.equals("TOPSIDE") || type.equals("TOPBOTSIDE")))
                    mode |= CHISEL_ICONS;
                if (block.getClass() == carvable && hasStandardSubmap(manager)) mode |= STANDARD_CHISEL_CUBE;
            }
            if (!pack.tiles.isEmpty() || extraIcon != null) {
                for (int face = 0; face < 6; face++) {
                    IIcon icon = block.getIcon(face, meta);
                    if (icon == null) continue;
                    if (extraIcon != null && extraIcon.isInstance(icon)) mode |= EXTRA_UTILITIES;
                    if (!pack.tiles.isEmpty() && pack.tiles.containsKey(icon.getIconName())) mode |= PACK;
                }
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            propagateFatal(failure);
        }
        if (common) values.common[meta] = mode + 1;
        else {
            if (values.extended == null) values.extended = new Int2IntOpenHashMap();
            values.extended.put(meta, mode + 1);
        }
        return mode;
    }

    private static boolean hasStandardSubmap(Object info) {
        // A mod can explicitly supply its own submap manager, even for a variation with a stock texture type.
        if (info == null || !info.getClass()
            .getName()
            .equals("com.cricketcraft.chisel.api.carving.VariationInfoBase")) return false;
        try {
            Field delegate = info.getClass()
                .getDeclaredField("manager");
            delegate.setAccessible(true);
            Object manager = delegate.get(info);
            if (manager == null) return false;
            Class<?> implementation = manager.getClass();
            String base = "com.cricketcraft.chisel.api.rendering.TextureType$SubmapManager";
            if (!implementation.getName()
                .equals(base + "Default")
                && !implementation.getName()
                    .equals(base + "ExistingIcon"))
                return false;
            Field type = implementation.getSuperclass()
                .getDeclaredField("type");
            type.setAccessible(true);
            return usesStandardFaces(((Enum<?>) type.get(manager)).name());
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unsupported) {
            return false;
        }
    }

    static boolean usesStandardFaces(String textureType) {
        // These stock managers leave the original RenderBlocks in place. CTMRenderer calls its renderStandardBlock.
        switch (textureType) {
            case "NORMAL":
            case "TOPSIDE":
            case "TOPBOTSIDE":
            case "CTMH":
            case "V9":
            case "V4":
            case "R16":
            case "R9":
            case "R4":
                return true;
            default:
                return false;
        }
    }

    public static String signature(Block block, int metadata, IBlockAccess world, int x, int y, int z) {
        int mode = mode(block, metadata);
        if (mode == 0) return "";
        try {
            boolean force = forceAllFaces(block);
            int visibleFaces = force && (mode & ~PACK) == 0 ? 63 : visibleFaces(block, world, x, y, z);
            if (visibleFaces == 0) return force ? "" : "hidden";
            Hasher hash = Hashing.murmur3_128()
                .newHasher();
            hash.putByte((byte) mode);
            hash.putByte((byte) visibleFaces);
            if ((mode & FUSED_QUARTZ) != 0) {
                if (quartz == null) quartz = new Quartz();
                quartz.paint(hash, world.getTileEntity(x, y, z));
            }
            if ((mode & EXTRA_UTILITIES) != 0) {
                // FakeRenderBlocks checks matching blocks and metadata in a 3x3x3 neighborhood, including the
                // layer in front of the face. It also recognizes face-specific CoFH facades.
                extraConnections(hash, block, metadata, world, x, y, z);
            }
            int neighborhood = -1;
            if ((mode & CHISEL_QUADRANTS) != 0) {
                if (chisel == null) {
                    Class<?> ctm = Class.forName("team.chisel.ctmlib.CTM");
                    chiselIndices = ctm
                        .getMethod("getSubmapIndices", IBlockAccess.class, int.class, int.class, int.class, int.class);
                    chiselIndices.setAccessible(true);
                    try {
                        disableObscuredFaces = ctm.getField("disableObscuredFaceCheckConfig");
                        disableObscuredFaces.setAccessible(true);
                    } catch (NoSuchFieldException otherChiselVersion) {
                        disableObscuredFaces = null;
                    }
                    chisel = ctm.getMethod("getInstance")
                        .invoke(null);
                }
                if (world != null && disableObscuredFaces != null
                    && chiselFacade != null
                    && chiselConnectable != null) {
                    neighborhood = chiselNeighborhood(
                        world.getBlock(x, y, z),
                        world.getBlockMetadata(x, y, z),
                        world,
                        x,
                        y,
                        z,
                        chiselFacade,
                        chiselConnectable);
                    if (neighborhood >= 0 && disableObscuredFaces.getBoolean(null)) neighborhood |= 1 << 27;
                }
            }
            for (ForgeDirection side : ForgeDirection.VALID_DIRECTIONS) {
                int face = side.ordinal();
                boolean visible = (visibleFaces & (1 << face)) != 0;
                // Chisel and Extra Utilities may cull faces inside their own nested RenderBlocks. Preserve
                // that distinction. A resource-pack override also applies to the outer renderer's forced faces.
                if (!visible && (!force || (mode & PACK) == 0)) continue;
                if (visible && (mode & FUSED_QUARTZ) != 0) quartz.face(hash, block, world, x, y, z, side);
                if ((mode & (PACK | CHISEL_ICONS)) != 0) {
                    IIcon icon = block.getIcon(world, x, y, z, face);
                    if ((mode & PACK) != 0 && icon != null) icon = pack.face(hash, icon, block, world, x, y, z, face);
                    putIcon(hash, icon);
                }
                if (visible && (mode & CHISEL_QUADRANTS) != 0) {
                    int[] parts = quadrants(world, x, y, z, face, neighborhood);
                    for (int part : parts) hash.putInt(part);
                }
            }
            return hash.hash()
                .toString();
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            propagateFatal(failure);
            return "";
        }
    }

    /**
     * Chisel tests eight in-plane neighbors per face and the cells directly in front of them. For ordinary
     * neighbors equality of block and metadata is the only input. A facade or IConnectable can consult arbitrary
     * world state and must run the native selector at this location.
     */
    static int chiselNeighborhood(Block block, int meta, IBlockAccess world, int x, int y, int z, Class<?> facade,
        Class<?> connectable) {
        int bits = 0, bit = 1;
        for (int dy = -1; dy <= 1; dy++) for (int dz = -1; dz <= 1; dz++) for (int dx = -1; dx <= 1; dx++, bit <<= 1) {
            if ((dx | dy | dz) == 0) continue;
            int nx = x + dx, ny = y + dy, nz = z + dz;
            Block neighbor = world.getBlock(nx, ny, nz);
            if (facade.isInstance(neighbor) || connectable.isInstance(neighbor)) return -1;
            if (neighbor != null && neighbor.equals(block) && world.getBlockMetadata(nx, ny, nz) == meta) bits |= bit;
        }
        return bits;
    }

    private static int[] quadrants(IBlockAccess world, int x, int y, int z, int face, int neighborhood)
        throws ReflectiveOperationException {
        if (neighborhood < 0) return (int[]) chiselIndices.invoke(chisel, world, x, y, z, face);
        int key = neighborhood | face << 28;
        int slot = it.unimi.dsi.fastutil.HashCommon.mix(key) & (chiselKeys.length - 1);
        int[] parts = chiselQuads[slot];
        if (parts == null || chiselKeys[slot] != key) {
            parts = (int[]) chiselIndices.invoke(chisel, world, x, y, z, face);
            chiselQuads[slot] = parts;
            chiselKeys[slot] = key;
        }
        return parts;
    }

    /** Ender IO supplies a custom metadata matcher to EnderCore (clear glass, fused quartz and framed variants). */
    private static final class Quartz {

        final Object renderer;
        final Method edges, allEdges, corner, sourceBlock, sourceMeta;
        final Class<?> painted;

        Quartz() throws ReflectiveOperationException {
            Class<?> host = Class.forName("crazypants.enderio.material.FusedQuartzRenderer");
            Field connected = host.getDeclaredField("connectedTextureRenderer");
            connected.setAccessible(true);
            renderer = connected.get(
                host.getConstructor()
                    .newInstance());
            Class<?> util = Class.forName("com.enderio.core.client.render.RenderUtil");
            Class<?> face = ForgeDirection.class;
            edges = util.getMethod(
                "getNonConectedEdgesForFace",
                IBlockAccess.class,
                int.class,
                int.class,
                int.class,
                face,
                Class.forName("com.enderio.core.api.client.render.IConnectedTextureRenderer"));
            allEdges = util.getMethod("getEdgesForFace", face);
            corner = connected.getType()
                .getDeclaredMethod(
                    "needsCorner",
                    face,
                    face,
                    List.class,
                    face,
                    Block.class,
                    double.class,
                    double.class,
                    double.class,
                    IBlockAccess.class);
            corner.setAccessible(true);
            painted = Class.forName("crazypants.enderio.machine.painter.TileEntityPaintedBlock");
            sourceBlock = painted.getMethod("getSourceBlock");
            sourceMeta = painted.getMethod("getSourceBlockMetadata");
        }

        void paint(Hasher hash, Object tile) throws ReflectiveOperationException {
            Block source = painted.isInstance(tile) ? (Block) sourceBlock.invoke(tile) : null;
            hash.putBoolean(source != null);
            if (source != null) {
                String name = Block.blockRegistry.getNameForObject(source);
                hash.putInt(name.length())
                    .putUnencodedChars(name)
                    .putInt((Integer) sourceMeta.invoke(tile));
            }
        }

        @SuppressWarnings("unchecked")
        void face(Hasher hash, Block block, IBlockAccess world, int x, int y, int z, ForgeDirection side)
            throws ReflectiveOperationException {
            List<ForgeDirection> draw = (List<ForgeDirection>) edges.invoke(null, world, x, y, z, side, renderer);
            List<ForgeDirection> plane = (List<ForgeDirection>) allEdges.invoke(null, side);
            for (int i = 0; i < plane.size(); i++) {
                ForgeDirection edge = plane.get(i), next = plane.get((i + 1) % plane.size());
                hash.putBoolean(draw.contains(edge));
                hash.putBoolean(
                    (Boolean) corner
                        .invoke(renderer, edge, next, draw, side, block, (double) x, (double) y, (double) z, world));
            }
        }
    }

    private static void propagateFatal(Throwable failure) {
        if (failure instanceof InvocationTargetException) {
            Throwable cause = failure.getCause();
            if (cause instanceof Error && !(cause instanceof LinkageError)) throw (Error) cause;
        }
    }

    private static void putIcon(Hasher hash, IIcon icon) throws ReflectiveOperationException {
        String name = icon == null ? "" : icon.getIconName();
        hash.putBytes(encodedName(name));
        if (icon == null || icon instanceof TextureAtlasSprite) return;
        // Chisel's TextureVirtual shares its parent's icon name. Encode its rectangle relative to the
        // stitched parent so the same appearance keeps its identity when the pack's atlas is rearranged.
        int[] rect;
        if (virtualIcon != null && virtualIcon.isInstance(icon)) {
            rect = subTextures.get(icon);
            if (rect == null) {
                if (parentIcon == null) {
                    parentIcon = virtualIcon.getDeclaredField("parentIcon");
                    parentIcon.setAccessible(true);
                }
                rect = relativeRect(icon, (IIcon) parentIcon.get(icon));
                subTextures.put(icon, rect);
            }
        } else {
            // Other renderers can reuse mutable icon wrappers for several tiles.
            IIcon parent = Minecraft.getMinecraft()
                .getTextureMapBlocks()
                .getAtlasSprite(name);
            rect = relativeRect(icon, parent);
        }
        for (int value : rect) hash.putInt(value);
    }

    /** Match Guava's length prefix and UTF-16 little-endian chars exactly, including unpaired surrogates. */
    static byte[] encodedName(String name) {
        int slot = name.hashCode() & (spriteNames.length - 1);
        if (!name.equals(spriteNames[slot])) {
            ByteBuffer bytes = ByteBuffer.allocate(4 + name.length() * 2)
                .order(ByteOrder.LITTLE_ENDIAN);
            bytes.putInt(name.length());
            for (int i = 0; i < name.length(); i++) bytes.putChar(name.charAt(i));
            encodedNames[slot] = bytes.array();
            spriteNames[slot] = name;
        }
        return encodedNames[slot];
    }

    static int[] relativeRect(IIcon icon, IIcon parent) {
        return new int[] { relative(icon.getMinU(), parent.getMinU(), parent.getMaxU()),
            relative(icon.getMaxU(), parent.getMinU(), parent.getMaxU()),
            relative(icon.getMinV(), parent.getMinV(), parent.getMaxV()),
            relative(icon.getMaxV(), parent.getMinV(), parent.getMaxV()) };
    }

    private static int relative(float value, float min, float max) {
        return Math.round(4096f * (value - min) / (max - min));
    }

    private static final Class<?> facade = optional("cofh.api.block.IBlockAppearance");
    private static Method supports, visualBlock, visualMeta;

    static void extraConnections(Hasher hash, Block block, int meta, IBlockAccess world, int x, int y, int z)
        throws ReflectiveOperationException {
        for (int dy = -1; dy <= 1; dy++) for (int dz = -1; dz <= 1; dz++) for (int dx = -1; dx <= 1; dx++) {
            if ((dx | dy | dz) == 0) continue;
            int nx = x + dx, ny = y + dy, nz = z + dz;
            Block next = world.getBlock(nx, ny, nz);
            int mask = 0;
            if (next == block) mask = world.getBlockMetadata(nx, ny, nz) == meta ? 63 : 0;
            else if (facade != null && facade.isInstance(next)) {
                if (supports == null) {
                    visualBlock = facade.getMethod(
                        "getVisualBlock",
                        IBlockAccess.class,
                        int.class,
                        int.class,
                        int.class,
                        ForgeDirection.class);
                    visualMeta = facade.getMethod(
                        "getVisualMeta",
                        IBlockAccess.class,
                        int.class,
                        int.class,
                        int.class,
                        ForgeDirection.class);
                    supports = facade.getMethod("supportsVisualConnections");
                }
                if ((Boolean) supports.invoke(next)) for (ForgeDirection face : ForgeDirection.VALID_DIRECTIONS) {
                    if (visualBlock.invoke(next, world, nx, ny, nz, face) == block
                        && (Integer) visualMeta.invoke(next, world, nx, ny, nz, face) == meta)
                        mask |= 1 << face.ordinal();
                }
            }
            hash.putByte((byte) mask);
        }
    }

    private static final class PackRules {

        final Map<Object, byte[]> ruleNames = new IdentityHashMap<Object, byte[]>();
        Map<?, ?> blocks = java.util.Collections.emptyMap(), tiles = java.util.Collections.emptyMap();
        Method resolve, current, compact, state, faceNumber, flip, neighborBits, clear;
        Field properties;

        PackRules() {
            try {
                if (!Class.forName("com.gtnewhorizons.angelica.config.AngelicaConfig")
                    .getField("enableMCPatcherForgeFeatures")
                    .getBoolean(null)
                    || !Class.forName("jss.notfine.config.MCPatcherForgeConfig$ConnectedTextures")
                        .getField("enabled")
                        .getBoolean(null))
                    return;
                Class<?> utils = Class.forName("com.prupe.mcpatcher.ctm.CTMUtils");
                Field rules = utils.getDeclaredField("overrides");
                rules.setAccessible(true);
                Object index = rules.get(null);
                Class<?> rule = Class.forName("com.prupe.mcpatcher.ctm.TileOverride");
                Class<?> context = Class.forName("com.prupe.mcpatcher.ctm.CTMUtils$CTMCompactContext");
                Class<?> renderState = Class.forName("com.prupe.mcpatcher.ctm.RenderBlockState");
                resolve = utils.getMethod(
                    "getBlockIcon",
                    IIcon.class,
                    Block.class,
                    IBlockAccess.class,
                    int.class,
                    int.class,
                    int.class,
                    int.class);
                current = utils.getMethod("getCurrentCompact");
                clear = utils.getMethod("clearCurrentCompact");
                compact = context.getMethod("compact");
                state = context.getMethod("renderBlockState");
                faceNumber = renderState.getMethod("getBlockFace");
                flip = Class.forName("com.prupe.mcpatcher.ctm.BlockOrientation")
                    .getMethod("flipFace");
                flip.setAccessible(true);
                neighborBits = rule.getDeclaredMethod("getNeighborBits", renderState, IIcon.class);
                neighborBits.setAccessible(true);
                properties = rule.getField("properties");
                for (Method method : new Method[] { resolve, current, clear, compact, state, faceNumber })
                    method.setAccessible(true);
                blocks = (Map<?, ?>) rules.getType()
                    .getMethod("getBlock")
                    .invoke(index);
                tiles = (Map<?, ?>) rules.getType()
                    .getMethod("getTile")
                    .invoke(index);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
                propagateFatal(unavailable);
            }
        }

        IIcon face(Hasher hash, IIcon icon, Block block, IBlockAccess world, int x, int y, int z, int face)
            throws ReflectiveOperationException {
            try {
                IIcon selected = (IIcon) resolve.invoke(null, icon, block, world, x, y, z, face);
                Object ctx = current.invoke(null);
                hash.putBoolean(ctx != null);
                if (ctx != null) {
                    // Compact CTM returns the original icon and defers its quadrant choice to renderFace*.
                    Object rule = compact.invoke(ctx), orientation = state.invoke(ctx);
                    boolean opposite = ForgeDirection.OPPOSITES[face] == (Integer) faceNumber.invoke(orientation);
                    if ((face == 0) != opposite) flip.invoke(orientation);
                    byte[] name = ruleNames.get(rule);
                    if (name == null) {
                        name = encodedName(
                            properties.get(rule)
                                .toString());
                        ruleNames.put(rule, name);
                    }
                    hash.putBytes(name);
                    hash.putInt((Integer) neighborBits.invoke(rule, orientation, selected));
                }
                return selected;
            } finally {
                clear.invoke(null);
            }
        }
    }
}
