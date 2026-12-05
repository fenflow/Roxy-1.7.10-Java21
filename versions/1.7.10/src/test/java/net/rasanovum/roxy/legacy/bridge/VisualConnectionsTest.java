package net.rasanovum.roxy.legacy.bridge;

import static org.junit.Assert.*;

import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.Collection;
import java.util.EnumSet;
import java.util.Set;

import net.minecraft.block.Block;
import net.minecraft.block.BlockFence;
import net.minecraft.block.BlockPane;
import net.minecraft.block.material.Material;
import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.IBlockAccess;
import net.minecraftforge.common.util.ForgeDirection;

import org.junit.Test;

public class VisualConnectionsTest {

    private static final ForgeDirection NORTH = ForgeDirection.NORTH, EAST = ForgeDirection.EAST;

    @Test
    public void railsUseTheBlockConnectionRulesAtTheActualNeighborCoordinates() {
        Block fence = new BlockFence("test", Material.wood) {

            @Override
            public boolean canConnectFenceTo(IBlockAccess world, int x, int y, int z) {
                return y == 19 && (x == 32 && z == -32 || x == 31 && z == -33);
            }
        };
        Block pane = new BlockPane("test", "edge", Material.iron, true) {

            @Override
            public boolean canPaneConnectTo(IBlockAccess world, int x, int y, int z, ForgeDirection side) {
                return y == 19 && side == EAST && x == 32 && z == -32;
            }

            @Override
            public boolean shouldSideBeRendered(IBlockAccess world, int x, int y, int z, int side) {
                return side == ForgeDirection.UP.ordinal();
            }
        };
        assertEquals("f" + (EAST.flag | NORTH.flag), VisualConnections.variant(fence, 0, null, 31, 19, -32));
        boolean[] open = { false };
        IBlockAccess world = (IBlockAccess) Proxy.newProxyInstance(
            getClass().getClassLoader(),
            new Class<?>[] { IBlockAccess.class },
            (proxy, method, args) -> {
                if (method.getReturnType() == int.class) return 256;
                return open[0] && (Integer) args[0] == 32 && (Integer) args[1] == 18 && (Integer) args[2] == -32;
            });
        int shape = EAST.flag | ForgeDirection.UP.flag;
        assertEquals("p" + shape, VisualConnections.variant(pane, 0, world, 31, 19, -32));
        open[0] = true;
        assertEquals("p" + (shape | (EAST.flag << 8)), VisualConnections.variant(pane, 0, world, 31, 19, -32));
    }

    @Test
    public void cablesDistinguishConnectedSidesDyeAndAttachments() throws Exception {
        CableHost tile = new CableHost();
        IBlockAccess world = (IBlockAccess) Proxy.newProxyInstance(
            getClass().getClassLoader(),
            new Class<?>[] { IBlockAccess.class },
            (proxy, method, args) -> null);
        String north = VisualConnections.cable(tile, world, 0, 64, 0);
        tile.centre.side = EAST;
        String east = VisualConnections.cable(tile, world, 0, 64, 0);
        assertNotEquals(north, east);
        tile.dye = 2;
        String painted = VisualConnections.cable(tile, world, 0, 64, 0);
        assertNotEquals(east, painted);
        tile.attachment = new Object();
        assertNotEquals(painted, VisualConnections.cable(tile, world, 0, 64, 0));
    }

    @Test
    public void pipeMaskIncludesMaterialColourAndFoamBits() throws Exception {
        Pipe pipe = new Pipe();
        pipe.mask = (byte) EAST.flag;
        String bare = VisualConnections.pipe(pipe);
        assertEquals(
            java.util.UUID.nameUUIDFromBytes(("gt:0:0:" + EAST.flag).getBytes(java.nio.charset.StandardCharsets.UTF_8))
                .toString(),
            bare);
        pipe.mask |= 64;
        assertNotEquals(bare, VisualConnections.pipe(pipe));
        pipe.mask = (byte) EAST.flag;
        pipe.dye++;
        assertNotEquals(bare, VisualConnections.pipe(pipe));
        pipe.dye = 0;
        pipe.type++;
        assertNotEquals(bare, VisualConnections.pipe(pipe));
        pipe.type = 0;
        assertEquals(bare, VisualConnections.pipe(pipe));
        assertSame(VisualConnections.pipe(pipe), VisualConnections.pipe(pipe));
        assertNull(VisualConnections.pipe(new TileEntity()));
    }

    @Test
    public void conduitBundlesKeepInternalAndExternalArmsPerMemberRegardlessOfCollectionOrder() throws Exception {
        Conduit a = new Conduit(), b = new Conduit();
        a.internal.add(NORTH);
        b.external.add(EAST);
        Bundle tile = new Bundle(a, b);
        String shape = VisualConnections.bundle(tile);
        assertEquals(shape, VisualConnections.bundle(new Bundle(b, a)));
        b.external.clear();
        b.internal.add(EAST);
        assertNotEquals(shape, VisualConnections.bundle(tile));
        b.internal.clear();
        b.external.add(EAST);
        b.mode++;
        assertNotEquals(shape, VisualConnections.bundle(tile));
    }

    private enum CableType {
        GLASS
    }

    public static final class CableHost extends TileEntity {

        final Cable centre = new Cable();
        int dye;
        Object attachment;

        public Object getPart(ForgeDirection side) {
            if (side == ForgeDirection.UNKNOWN) return centre;
            return side == NORTH ? attachment : null;
        }

        public Object getFacadeContainer() {
            return null;
        }

        public int getColor() {
            return dye;
        }
    }

    public static final class Cable {

        ForgeDirection side = NORTH;

        public CableType getCableConnectionType() {
            return CableType.GLASS;
        }

        public boolean isConnected(ForgeDirection dir) {
            return dir == side;
        }

        public int getCableColor() {
            return 0;
        }
    }

    public static final class Pipe extends TileEntity {

        int type, dye;
        byte mask;

        public byte getConnections() {
            return mask;
        }

        public byte getColorization() {
            return (byte) dye;
        }

        public int getMetaTileID() {
            return type;
        }

        public boolean hasCoverAtSide(ForgeDirection side) {
            return false;
        }
    }

    public static final class Bundle extends TileEntity {

        final Collection<Conduit> members;

        Bundle(Conduit... members) {
            this.members = Arrays.asList(members);
        }

        public Collection<Conduit> getConduits() {
            return members;
        }

        public Block getFacadeId() {
            return null;
        }
    }

    public static final class Conduit {

        final Set<ForgeDirection> external = EnumSet.noneOf(ForgeDirection.class),
            internal = EnumSet.noneOf(ForgeDirection.class);
        int mode;

        public Set<ForgeDirection> getConduitConnections() {
            return internal;
        }

        public Set<ForgeDirection> getExternalConnections() {
            return external;
        }

        public int getConnectionMode(ForgeDirection side) {
            return mode;
        }

        public ItemStack createItem() {
            return null;
        }
    }
}
