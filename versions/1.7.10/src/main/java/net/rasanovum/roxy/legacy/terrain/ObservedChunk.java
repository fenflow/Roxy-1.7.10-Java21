package net.rasanovum.roxy.legacy.terrain;

import net.minecraft.block.Block;
import net.minecraft.init.Blocks;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.ChunkPosition;
import net.minecraft.world.EnumSkyBlock;
import net.minecraft.world.IBlockAccess;
import net.minecraft.world.World;
import net.minecraft.world.biome.BiomeGenBase;
import net.minecraft.world.chunk.Chunk;
import net.minecraftforge.common.util.ForgeDirection;

/** Read-only view of a received chunk, still usable after the client provider unloads it. */
final class ObservedChunk implements IBlockAccess {

    final Chunk chunk;
    final BiomeGenBase[] biomes = new BiomeGenBase[256];
    final boolean noSky;
    private final World world;
    private final Chunk[] neighbors = new Chunk[9];
    private int checkedNeighbors;
    int missingNeighbors;
    int contextBorders;
    boolean ready;

    ObservedChunk(Chunk chunk, World world) {
        this.chunk = chunk;
        this.world = world;
        noSky = world.provider.hasNoSky;
    }

    void prepare() {
        missingNeighbors = 0;
        contextBorders = 0;
        checkedNeighbors = 0;
        if (ready) return;
        for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++)
            biomes[x + z * 16] = chunk.getBiomeGenForWorldCoords(x, z, world.getWorldChunkManager());
        ready = true;
    }

    /** Directions from the current section into sections which could change this block's appearance. */
    static int borderDirections(int x, int y, int z) {
        int center = 1 << 13;
        int mask = center;
        if ((x & 15) == 0) mask |= mask >>> 1;
        else if ((x & 15) == 15) mask |= mask << 1;
        if ((y & 15) == 0) mask |= mask >>> 3;
        else if ((y & 15) == 15) mask |= mask << 3;
        if ((z & 15) == 0) mask |= mask >>> 9;
        else if ((z & 15) == 15) mask |= mask << 9;
        return mask & ~center;
    }

    /** dx/dz point from this column toward the edited range. Direct edits always take precedence. */
    static int changedSections(int[] borders, int dx, int dz, int firstY, int lastY, int expandedFirstY,
        int expandedLastY) {
        int from = Math.max(0, firstY), to = Math.min(15, lastY);
        int direct = dx == 0 && dz == 0 && from <= to ? ((2 << to) - 1) & (-1 << from) : 0;
        if (borders == null || (direct != 0 && expandedFirstY >= firstY && expandedLastY <= lastY)) return direct;
        int result = direct;
        for (int sy = expandedFirstY; sy <= expandedLastY; sy++) {
            int dy = sy < firstY ? 1 : sy > lastY ? -1 : 0;
            if ((borders[sy] & (1 << (13 + dx + 3 * dy + 9 * dz))) != 0) result |= 1 << sy;
        }
        return result;
    }

    private boolean inside(int x, int y, int z) {
        return y >= 0 && y < 256 && x >> 4 == chunk.xPosition && z >> 4 == chunk.zPosition;
    }

    private Chunk source(int x, int y, int z) {
        if (y < 0 || y >= 256) return null;
        int dx = (x >> 4) - chunk.xPosition, dz = (z >> 4) - chunk.zPosition;
        if (dx == 0 && dz == 0) return chunk;
        if (dx < -1 || dx > 1 || dz < -1 || dz > 1) return null;
        int slot = 4 + dx + 3 * dz;
        // Look up each requested neighbor once per section and retain received data across an unload.
        if ((checkedNeighbors & (1 << slot)) == 0) {
            checkedNeighbors |= 1 << slot;
            if (world.getChunkProvider()
                .chunkExists(x >> 4, z >> 4)) {
                Chunk loaded = world.getChunkFromChunkCoords(x >> 4, z >> 4);
                if (!(loaded instanceof net.minecraft.world.chunk.EmptyChunk)) neighbors[slot] = loaded;
            }
        }
        Chunk neighbor = neighbors[slot];
        if (neighbor == null) missingNeighbors |= 1 << slot;
        return neighbor;
    }

    public Block getBlock(int x, int y, int z) {
        Chunk at = source(x, y, z);
        return at == null ? Blocks.air : at.getBlock(x & 15, y, z & 15);
    }

    public int getBlockMetadata(int x, int y, int z) {
        Chunk at = source(x, y, z);
        return at == null ? 0 : at.getBlockMetadata(x & 15, y, z & 15);
    }

    public TileEntity getTileEntity(int x, int y, int z) {
        Chunk at = source(x, y, z);
        return at == null ? null : (TileEntity) at.chunkTileEntityMap.get(new ChunkPosition(x & 15, y, z & 15));
    }

    int light(EnumSkyBlock kind, int x, int y, int z) {
        if (kind == EnumSkyBlock.Sky && noSky) return 0;
        if (y < 0) return 0;
        if (y >= 256) return kind.defaultLightValue;
        if (inside(x, y, z)) return chunk.getSavedLightValue(kind, x & 15, y, z & 15);
        // Never load a neighbor just to sample light. Missing neighbors must not introduce full
        // skylight along underground chunk edges; use the nearest received edge as a fallback.
        if (world.getChunkProvider()
            .chunkExists(x >> 4, z >> 4))
            return world.getChunkFromChunkCoords(x >> 4, z >> 4)
                .getSavedLightValue(kind, x & 15, y, z & 15);
        int localX = Math.max(0, Math.min(15, x - chunk.xPosition * 16));
        int localZ = Math.max(0, Math.min(15, z - chunk.zPosition * 16));
        return chunk.getSavedLightValue(kind, localX, y, localZ);
    }

    public int getLightBrightnessForSkyBlocks(int x, int y, int z, int emission) {
        int sky = light(EnumSkyBlock.Sky, x, y, z);
        int block = Math.max(emission, light(EnumSkyBlock.Block, x, y, z));
        return sky << 20 | block << 4;
    }

    public boolean isAirBlock(int x, int y, int z) {
        return getBlock(x, y, z) == Blocks.air;
    }

    public BiomeGenBase getBiomeGenForCoords(int x, int z) {
        if (!inside(x, 0, z)) {
            Chunk at = source(x, 0, z);
            if (at != null) return at.getBiomeGenForWorldCoords(x & 15, z & 15, world.getWorldChunkManager());
        }
        return biomes[(x & 15) + (z & 15) * 16];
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
        Chunk at = source(x, y, z);
        return at == null ? fallback
            : at.getBlock(x & 15, y, z & 15)
                .isSideSolid(this, x, y, z, side);
    }
}
