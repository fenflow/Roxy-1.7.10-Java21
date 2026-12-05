package net.rasanovum.roxy.legacy.bridge;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import net.minecraft.block.Block;
import net.minecraft.block.BlockFence;
import net.minecraft.block.BlockPane;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.IBlockAccess;
import net.minecraftforge.common.util.ForgeDirection;

/** Client-thread appearance keys for connected models. Only render properties enter a saved key. */
public final class VisualConnections {

    private enum Family {
        NONE,
        FENCE,
        PANE,
        AE_CABLE,
        GT_MACHINE,
        ENDER_CONDUIT
    }

    private static final ClassValue<Family> FAMILIES = new ClassValue<Family>() {

        @Override
        protected Family computeValue(Class<?> type) {
            if (BlockFence.class.isAssignableFrom(type)) return Family.FENCE;
            if (BlockPane.class.isAssignableFrom(type)) return Family.PANE;
            for (Class<?> base = type; base != null; base = base.getSuperclass()) {
                switch (base.getName()) {
                    case "appeng.block.networking.BlockCableBus":
                        return Family.AE_CABLE;
                    case "gregtech.common.blocks.BlockMachines":
                        return Family.GT_MACHINE;
                    case "crazypants.enderio.conduit.BlockConduitBundle":
                        return Family.ENDER_CONDUIT;
                    default:
                        break;
                }
            }
            return Family.NONE;
        }
    };

    private VisualConnections() {}

    private static final ClassValue<Boolean> PIPE_TILES = new ClassValue<Boolean>() {

        @Override
        protected Boolean computeValue(Class<?> type) {
            try {
                return Class
                    .forName("gregtech.api.interfaces.tileentity.IPipeRenderedTileEntity", false, type.getClassLoader())
                    .isAssignableFrom(type);
            } catch (ClassNotFoundException | SecurityException | LinkageError unavailable) {
                return false;
            }
        }
    };

    public static boolean handles(Block block) {
        return FAMILIES.get(block.getClass()) != Family.NONE;
    }

    static boolean isCableBus(Block block) {
        return FAMILIES.get(block.getClass()) == Family.AE_CABLE;
    }

    /** These multipart renderers select material colours per quad, independently of the block colour multiplier. */
    static boolean usesMaterialColours(Block block, IBlockAccess access, int x, int y, int z) {
        Family family = FAMILIES.get(block.getClass());
        if (family != Family.GT_MACHINE && family != Family.AE_CABLE && family != Family.ENDER_CONDUIT) return false;
        TileEntity tile = access.getTileEntity(x, y, z);
        return tile != null && (family != Family.GT_MACHINE || PIPE_TILES.get(tile.getClass()));
    }

    /** A null result leaves the block on its usual static or representative tile-model path. */
    public static String variant(Block block, int meta, IBlockAccess access, int x, int y, int z) {
        Family family = FAMILIES.get(block.getClass());
        if (family == Family.NONE) return null;
        try {
            if (family == Family.FENCE || family == Family.PANE) {
                int mask = 0;
                for (ForgeDirection side : ForgeDirection.VALID_DIRECTIONS) {
                    int nx = x + side.offsetX, ny = y + side.offsetY, nz = z + side.offsetZ;
                    if (side.offsetY != 0) {
                        if (family == Family.PANE && block.shouldSideBeRendered(access, nx, ny, nz, side.ordinal()))
                            mask |= side.flag;
                    } else if (family == Family.PANE ? ((BlockPane) block).canPaneConnectTo(access, nx, y, nz, side)
                        : ((BlockFence) block).canConnectFenceTo(access, nx, y, nz)) mask |= side.flag;
                }
                if (family == Family.FENCE) return "f" + mask;
                if (block.getRenderType() == 18) mask = paneCaps(mask, access, x, y, z);
                return "p" + mask;
            }
            TileEntity tile = access.getTileEntity(x, y, z);
            if (tile == null) return null;
            switch (family) {
                case AE_CABLE:
                    return cable(tile, access, x, y, z);
                case GT_MACHINE:
                    return PIPE_TILES.get(tile.getClass()) ? pipe(tile) : null;
                case ENDER_CONDUIT:
                    return bundle(tile);
                default:
                    return null;
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unsupported) {
            return null;
        }
    }

    private static int paneCaps(int mask, IBlockAccess world, int x, int y, int z) {
        // RenderBlocks draws half a cap over an arm if a pane covers the centre but the diagonal is open.
        boolean top = (mask & ForgeDirection.UP.flag) == 0 && y < world.getHeight() - 1;
        boolean bottom = (mask & ForgeDirection.DOWN.flag) == 0 && y > 1;
        if (!top && !bottom) return mask;
        int arms = mask & 0x3c; // N/S/W/E. A free-standing pane draws all four arms.
        for (ForgeDirection side : ForgeDirection.VALID_DIRECTIONS) {
            if (side.offsetY != 0 || (arms != 0 && (arms & side.flag) == 0)) continue;
            int nx = x + side.offsetX, nz = z + side.offsetZ;
            if (top && world.isAirBlock(nx, y + 1, nz)) mask |= side.flag << 4;
            if (bottom && world.isAirBlock(nx, y - 1, nz)) mask |= side.flag << 8;
        }
        return mask;
    }

    static String cable(TileEntity tile, IBlockAccess world, int x, int y, int z) throws ReflectiveOperationException {
        Object centre = GET_PART.call(tile, ForgeDirection.UNKNOWN);
        Object facades = GET_FACADES.call(tile);
        if (facades != null && Boolean.TRUE.equals(FACADES_EMPTY.optional(facades))) facades = null;
        // Older captures inherited the previous native pass and could persist only a glass fallback or facade.
        // Give both-pass captures a new identity so observing a cable also repairs its existing LOD.
        StringBuilder key = new StringBuilder("ae/pass01");
        appendPart(key, centre);
        key.append('/')
            .append(GET_COLOR.call(tile));
        if (centre != null && IS_CONNECTED.present(centre)) {
            String cableType = ((Enum<?>) CABLE_TYPE.call(centre)).name();
            key.append('/')
                .append(cableType)
                .append('/')
                .append(CABLE_COLOR.call(centre));
            int[] channels = cableType.equals("SMART") || cableType.equals("DENSE") ? (int[]) CHANNELS.optional(centre)
                : null;
            for (ForgeDirection side : ForgeDirection.VALID_DIRECTIONS) {
                if (!Boolean.TRUE.equals(IS_CONNECTED.call(centre, side))) continue;
                key.append('+')
                    .append(side.ordinal());
                if (channels != null && channels.length > side.ordinal()) {
                    int count = channels[side.ordinal()];
                    // The renderer maps counts and the cable's client-side power flag to overlay textures.
                    key.append(':')
                        .append(CHANNEL_TEXTURE.optional(centre, count, false));
                    key.append(':')
                        .append(CHANNEL_TEXTURE.optional(centre, count, true));
                }
                // AE changes the arm texture/size where two kinds or colours of cable meet.
                TileEntity adjacent = world.getTileEntity(x + side.offsetX, y + side.offsetY, z + side.offsetZ);
                if (adjacent != null && NEIGHBOUR_CABLE.present(adjacent)) {
                    key.append(':')
                        .append(NEIGHBOUR_CABLE.call(adjacent, side.getOpposite()));
                    key.append(':')
                        .append(GET_COLOR.optional(adjacent));
                }
            }
        }
        for (ForgeDirection side : ForgeDirection.VALID_DIRECTIONS) {
            Object part = GET_PART.call(tile, side);
            Object facade = facades == null ? null : GET_FACADE.call(facades, side);
            if (part == null && facade == null) continue;
            key.append(';')
                .append(side.ordinal());
            appendPart(key, part);
            if (facade != null) {
                key.append(":facade:");
                appendItem(key, (Item) FACADE_ITEM.call(facade), ((Number) FACADE_DAMAGE.call(facade)).intValue());
            }
        }
        return digest(key);
    }

    private static void appendPart(StringBuilder key, Object part) throws ReflectiveOperationException {
        if (part == null) return;
        key.append(':')
            .append(
                part.getClass()
                    .getName());
        // Parts can share an implementation class and select a texture by item damage.
        if (PartStack.WORLD != null) appendStack(key, (ItemStack) PartStack.STACK.optional(part, PartStack.WORLD));
    }

    static String pipe(TileEntity tile) throws ReflectiveOperationException {
        // GT uses one block for both pipes and machines. Only pipes implement this renderer API.
        if (!PIPE_CONNECTIONS.present(tile)) return null;
        StringBuilder key = new StringBuilder("gt:");
        key.append(META_TILE_ID.call(tile))
            .append(':')
            .append(PIPE_COLOR.call(tile));
        // GT also encodes its foam state in the high bits of this byte.
        key.append(':')
            .append(((Number) PIPE_CONNECTIONS.call(tile)).intValue() & 255);
        // The stock GT pipe updates this bit mask in applyCover each time it installs/removes a cover.
        // Keep calling hasCoverAtSide on other implementations, which may override its behavior.
        int coverMask = -1;
        if (tile.getClass()
            .getName()
            .equals("gregtech.api.metatileentity.BaseMetaPipeEntity")) {
            Number valid = (Number) VALID_COVERS.optional(tile);
            if (valid != null) coverMask = valid.intValue() & 63;
        }
        for (ForgeDirection side : ForgeDirection.VALID_DIRECTIONS) {
            if (coverMask >= 0 ? (coverMask & side.flag) == 0 : !Boolean.TRUE.equals(HAS_COVER.call(tile, side)))
                continue;
            Object cover = GET_COVER.call(tile, side);
            key.append(';')
                .append(side.ordinal())
                .append(':')
                .append(
                    cover.getClass()
                        .getName());
            appendStack(key, (ItemStack) COVER_ITEM.call(tile, side));
            Block facade = (Block) GT_FACADE.optional(cover);
            if (facade != null) key.append(':')
                .append(Block.blockRegistry.getNameForObject(facade))
                .append(':')
                .append(GT_FACADE_META.call(cover));
        }
        return digest(key);
    }

    static String bundle(TileEntity tile) throws ReflectiveOperationException {
        StringBuilder key = new StringBuilder("eio");
        Block facade = (Block) BUNDLE_FACADE.call(tile);
        if (facade != null) key.append(':')
            .append(Block.blockRegistry.getNameForObject(facade))
            .append(':')
            .append(BUNDLE_FACADE_META.call(tile))
            .append(':')
            .append(BUNDLE_FACADE_TYPE.optional(tile));
        List<String> conduits = new ArrayList<String>();
        for (Object conduit : (Collection<?>) CONDUITS.call(tile)) {
            StringBuilder entry = new StringBuilder(
                conduit.getClass()
                    .getName());
            appendStack(entry, (ItemStack) CONDUIT_ITEM.call(conduit));
            int external = directionMask((Collection<?>) EXTERNAL.call(conduit));
            entry.append(':')
                .append(directionMask((Collection<?>) INTERNAL.call(conduit)))
                .append(':')
                .append(external);
            for (ForgeDirection side : ForgeDirection.VALID_DIRECTIONS) {
                if ((external & side.flag) == 0) continue;
                entry.append(';')
                    .append(side.ordinal())
                    .append(':')
                    .append(MODE.call(conduit, side));
                entry.append(':')
                    .append(INPUT_COLOR.optional(conduit, side))
                    .append(':')
                    .append(OUTPUT_COLOR.optional(conduit, side))
                    .append(':')
                    .append(SIGNAL_COLOR.optional(conduit, side));
            }
            conduits.add(entry.toString());
        }
        Collections.sort(conduits);
        for (String conduit : conduits) key.append('|')
            .append(conduit);
        return digest(key);
    }

    private static int directionMask(Collection<?> directions) {
        int mask = 0;
        for (Object direction : directions)
            if (direction != ForgeDirection.UNKNOWN) mask |= ((ForgeDirection) direction).flag;
        return mask;
    }

    private static final String[] descriptions = new String[1024];
    private static final String[] digests = new String[descriptions.length];

    private static String digest(StringBuilder key) {
        // Tile and neighbor properties were read for this observation. Reuse only an exact, complete description.
        String description = key.toString();
        int slot = it.unimi.dsi.fastutil.HashCommon.mix(description.hashCode()) & (descriptions.length - 1);
        if (!description.equals(descriptions[slot])) {
            digests[slot] = UUID.nameUUIDFromBytes(description.getBytes(StandardCharsets.UTF_8))
                .toString();
            descriptions[slot] = description;
        }
        return digests[slot];
    }

    private static void appendStack(StringBuilder key, ItemStack stack) {
        if (stack != null) appendItem(key, stack.getItem(), stack.getItemDamage());
    }

    private static void appendItem(StringBuilder key, Item item, int damage) {
        if (item != null) key.append(':')
            .append(Item.itemRegistry.getNameForObject(item))
            .append('@')
            .append(damage);
    }

    /** Resolve optional mod methods once per implementation class, including missing optional features. */
    private static final class Call {

        private static final Object[] NO_ARGS = new Object[0];
        private static final Object[][] SIDE_ARGS = new Object[ForgeDirection.values().length][];
        static {
            for (ForgeDirection side : ForgeDirection.values()) SIDE_ARGS[side.ordinal()] = new Object[] { side };
        }

        final String name;
        final Class<?>[] parameters;
        final ClassValue<Optional<Method>> methods = new ClassValue<Optional<Method>>() {

            @Override
            protected Optional<Method> computeValue(Class<?> type) {
                try {
                    Method method = type.getMethod(name, parameters);
                    method.setAccessible(true);
                    return Optional.of(method);
                } catch (NoSuchMethodException missingPublicMethod) {
                    // AE's channel-overlay accessors are package/protected methods on PartCable.
                    for (Class<?> base = type; base != null; base = base.getSuperclass()) {
                        try {
                            Method method = base.getDeclaredMethod(name, parameters);
                            method.setAccessible(true);
                            return Optional.of(method);
                        } catch (NoSuchMethodException ignored) {}
                    }
                    return Optional.empty();
                }
            }
        };

        Call(String name, Class<?>... parameters) {
            this.name = name;
            this.parameters = parameters;
        }

        boolean present(Object receiver) {
            return methods.get(receiver.getClass())
                .isPresent();
        }

        Object optional(Object receiver, Object... args) throws ReflectiveOperationException {
            Method method = methods.get(receiver.getClass())
                .orElse(null);
            return method == null ? null : invoke(method, receiver, args);
        }

        Object optional(Object receiver) throws ReflectiveOperationException {
            return optional(receiver, NO_ARGS);
        }

        Object optional(Object receiver, ForgeDirection side) throws ReflectiveOperationException {
            return optional(receiver, SIDE_ARGS[side.ordinal()]);
        }

        Object call(Object receiver) throws ReflectiveOperationException {
            return call(receiver, NO_ARGS);
        }

        Object call(Object receiver, ForgeDirection side) throws ReflectiveOperationException {
            return call(receiver, SIDE_ARGS[side.ordinal()]);
        }

        Object call(Object receiver, Object... args) throws ReflectiveOperationException {
            Method method = methods.get(receiver.getClass())
                .orElse(null);
            if (method == null) throw new NoSuchMethodException(name);
            return invoke(method, receiver, args);
        }

        private static Object invoke(Method method, Object receiver, Object[] args)
            throws ReflectiveOperationException {
            try {
                return method.invoke(receiver, args);
            } catch (InvocationTargetException wrapped) {
                if (wrapped.getCause() instanceof Error) throw (Error) wrapped.getCause();
                throw wrapped;
            }
        }
    }

    private static final Class<?> SIDE = ForgeDirection.class;
    private static final Call GET_PART = new Call("getPart", SIDE), GET_FACADES = new Call("getFacadeContainer"),
        FACADES_EMPTY = new Call("isEmpty"), GET_FACADE = new Call("getFacade", SIDE),
        FACADE_ITEM = new Call("getItem"), FACADE_DAMAGE = new Call("getItemDamage"), GET_COLOR = new Call("getColor"),
        CABLE_COLOR = new Call("getCableColor"), CABLE_TYPE = new Call("getCableConnectionType"),
        IS_CONNECTED = new Call("isConnected", SIDE), NEIGHBOUR_CABLE = new Call("getCableConnectionType", SIDE),
        CHANNELS = new Call("getChannelsOnSide"), CHANNEL_TEXTURE = new Call("getChannelTex", int.class, boolean.class);
    private static final Call PIPE_CONNECTIONS = new Call("getConnections"), META_TILE_ID = new Call("getMetaTileID"),
        VALID_COVERS = new Call("getValidCoversMask"), PIPE_COLOR = new Call("getColorization"),
        HAS_COVER = new Call("hasCoverAtSide", SIDE), GET_COVER = new Call("getCoverAtSide", SIDE),
        COVER_ITEM = new Call("getCoverItemAtSide", SIDE), GT_FACADE = new Call("getFacadeBlock"),
        GT_FACADE_META = new Call("getFacadeMeta");
    private static final Call CONDUITS = new Call("getConduits"), BUNDLE_FACADE = new Call("getFacadeId"),
        BUNDLE_FACADE_META = new Call("getFacadeMetadata"), BUNDLE_FACADE_TYPE = new Call("getFacadeType"),
        CONDUIT_ITEM = new Call("createItem"), EXTERNAL = new Call("getExternalConnections"),
        INTERNAL = new Call("getConduitConnections"), MODE = new Call("getConnectionMode", SIDE),
        INPUT_COLOR = new Call("getInputColor", SIDE), OUTPUT_COLOR = new Call("getOutputColor", SIDE),
        SIGNAL_COLOR = new Call("getSignalColor", SIDE);

    /** Defer optional AE2 linkage until an AE2 part is present. */
    private static final class PartStack {

        static final Object WORLD = world();
        static final Call STACK = WORLD == null ? null : new Call("getItemStack", WORLD.getClass());

        private static Object world() {
            try {
                return Class.forName("appeng.api.parts.PartItemStack", false, VisualConnections.class.getClassLoader())
                    .getField("World")
                    .get(null);
            } catch (ReflectiveOperationException | LinkageError absent) {
                return null;
            }
        }
    }
}
