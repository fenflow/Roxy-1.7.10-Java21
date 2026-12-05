package net.rasanovum.roxy.legacy.terrain;

import java.lang.reflect.Method;
import java.nio.FloatBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import net.minecraft.block.Block;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.client.resources.IReloadableResourceManager;
import net.minecraft.client.resources.IResourceManager;
import net.minecraft.client.resources.IResourceManagerReloadListener;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.init.Blocks;
import net.minecraft.util.ChatComponentText;
import net.minecraft.util.MathHelper;
import net.minecraft.world.EnumSkyBlock;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.EmptyChunk;
import net.minecraftforge.client.event.EntityViewRenderEvent;
import net.minecraftforge.client.event.RenderGameOverlayEvent;
import net.minecraftforge.client.event.RenderWorldLastEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.common.config.Configuration;
import net.rasanovum.roxy.legacy.bridge.ConnectedTextures;
import net.rasanovum.roxy.legacy.bridge.LegacyMapper;
import net.rasanovum.roxy.legacy.bridge.LegacyModelInputs;
import net.rasanovum.roxy.legacy.bridge.ObservedModelStore;
import net.rasanovum.roxy.legacy.bridge.VisualConnections;
import net.rasanovum.roxy.legacy.loader.ExternalVoxyLoader;
import net.rasanovum.roxy.legacy.loader.LoadDiagnostics;
import net.rasanovum.roxy.legacy.loader.VoxyJarLocator;
import net.rasanovum.roxy.legacy.shader.ShaderHooks;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;

import cpw.mods.fml.common.FMLCommonHandler;
import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.gameevent.TickEvent;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;

/** Experimental client lifecycle for the actual external Voxy renderer. */
public final class ModernTerrain implements IResourceManagerReloadListener {

    public static final ModernTerrain INSTANCE = new ModernTerrain();
    private static final Logger LOG = LogManager.getLogger("Roxy");
    private final Minecraft mc = Minecraft.getMinecraft();
    private ExternalVoxyLoader loader;
    private Object runtime;
    private WorldClient world;
    private WorldClient observedWorld;
    private Method ingest, ingestCapacity, registerBlock, registerBiome, draw, prepare, close, debug;
    private final Map<Block, CapturedBlock> states = new IdentityHashMap<Block, CapturedBlock>();
    private final Map<Long, int[]> missingBorders = new HashMap<Long, int[]>();
    private final Map<Long, int[]> contextBorders = new HashMap<Long, int[]>();
    private ObservedModelStore observedModels;
    private final java.util.Set<Block> unsafeProperties = java.util.Collections
        .newSetFromMap(new IdentityHashMap<Block, Boolean>());
    private final Map<Integer, Integer> biomes = new HashMap<Integer, Integer>();
    private final CaptureQueue<ObservedChunk> queue = new CaptureQueue<ObservedChunk>();
    private final Map<Long, Long> captured = new java.util.concurrent.ConcurrentHashMap<Long, Long>();
    private final Map<Long, Integer> dirty = new LinkedHashMap<Long, Integer>();
    // Keep only sections that have needed live updates. 256 packed sections occupy at most 8 MiB.
    private final Long2ObjectLinkedOpenHashMap<RecentSection> recent = new Long2ObjectLinkedOpenHashMap<RecentSection>();
    private PendingCapture active;
    private boolean preferChanges = true;
    private long captureTimeThisFrame;
    private static final long FRAME_CAPTURE_NANOS = 6_000_000L;
    private final WorldChanges changes = new WorldChanges(this);
    private long ticks;
    private int sections;
    private boolean enabled;
    private Configuration config;
    private boolean hud;
    private Object shaderPipeline;
    private int distanceChunks = 64;
    private String failure;
    private boolean renderedThisFrame;
    private final FloatBuffer matrixBuffer = BufferUtils.createFloatBuffer(16);
    private final float[] projection = new float[16];
    private final float[] modelView = new float[16];
    private static final int[][] LIGHT_NEIGHBORS = { { 0, 1, 0 }, { 1, 0, 0 }, { -1, 0, 0 }, { 0, 0, 1 },
        { 0, 0, -1 } };

    private ModernTerrain() {}

    public void initialize() {
        config = new Configuration(
            mc.mcDataDir.toPath()
                .resolve("config/roxy.cfg")
                .toFile());
        config.load();
        enabled = config
            .getBoolean("enabled", "voxy", true, "Render distant terrain using the separate external Voxy JAR.");
        distanceChunks = config
            .getInt("distanceChunks", "voxy", 64, 8, 128, "Maximum Voxy terrain distance in chunks.");
        hud = config.getBoolean("hud", "voxy", false, "Show Voxy status outside the debug screen.");
        config.save();
        MinecraftForge.EVENT_BUS.register(this);
        FMLCommonHandler.instance()
            .bus()
            .register(this);
        ((IReloadableResourceManager) mc.getResourceManager()).registerReloadListener(this);
    }

    public String toggle() {
        setEnabled(!enabled);
        return status();
    }

    public void setEnabled(boolean value) {
        enabled = value;
        failure = null;
        if (!enabled) stop();
        config.get("voxy", "enabled", true)
            .set(enabled);
        config.save();
    }

    public void setDistance(int chunks) {
        if (chunks < 8 || chunks > 128) throw new IllegalArgumentException("Distance must be 8–128 chunks");
        distanceChunks = chunks;
        config.get("voxy", "distanceChunks", 64)
            .set(chunks);
        config.save();
        if (runtime != null) try {
            runtime.getClass()
                .getMethod("setDistance", int.class)
                .invoke(runtime, chunks);
        } catch (Exception error) {
            fail(error);
        }
    }

    public void toggleHud() {
        hud = !hud;
        config.get("voxy", "hud", false)
            .set(hud);
        config.save();
    }

    public String status() {
        if (failure != null) return "Voxy modern renderer failed: " + failure;
        return "Voxy " + (enabled ? "ON" : "OFF")
            + ", "
            + sections
            + " sections captured, "
            + queue.size()
            + " chunks pending, "
            + LegacyModelInputs.fallbackCount()
            + " model fallbacks, "
            + distanceChunks
            + "-chunk distance";
    }

    public boolean isEnabled() {
        return enabled && failure == null;
    }

    /** Fixed labels and counters only; status() may contain private exception text. */
    public String supportState() {
        return "renderer.state="
            + (failure != null ? "failed" : !enabled ? "disabled" : runtime != null ? "running" : "waiting")
            + "\nrenderer.capturedSections="
            + sections
            + "\nrenderer.pendingChunks="
            + queue.size()
            + "\nrenderer.modelFallbacks="
            + LegacyModelInputs.fallbackCount()
            + "\n";
    }

    public int distance() {
        return distanceChunks;
    }

    private void start() throws Exception {
        if (mc.theWorld == null) return;
        net.rasanovum.roxy.legacy.loader.RenderBackendGuard.requireOpenGl();
        if (observedWorld != null && observedWorld != mc.theWorld) stop(false);
        observedWorld = mc.theWorld;
        shaderPipeline = ShaderHooks.activePipeline();
        world = mc.theWorld;
        Path game = mc.mcDataDir.toPath();
        if (loader == null)
            loader = new ExternalVoxyLoader(VoxyJarLocator.find(game), game.resolve("roxy/runtime-libs"));
        Class<?> type = loader.loadClass("net.rasanovum.roxy.legacy.modern.TerrainRuntime");
        String identity = mc.isIntegratedServerRunning() ? "local:" + mc.getIntegratedServer()
            .getFolderName() : "server:" + (mc.func_147104_D() == null ? "unknown" : mc.func_147104_D().serverIP);
        Path database = game.resolve("roxy/voxy-worlds")
            .resolve(
                UUID.nameUUIDFromBytes(identity.getBytes(StandardCharsets.UTF_8))
                    .toString())
            .resolve("dim" + world.provider.dimensionId);
        runtime = type.getConstructor(Path.class, Path.class)
            .newInstance(game, database);
        close = type.getMethod("close");
        if (observedModels == null) observedModels = new ObservedModelStore(database);
        for (String entry : (String[]) type.getMethod("requiredModels")
            .invoke(runtime)) {
            String[] parts = entry.split("\t", -1);
            LegacyModelInputs.captureCached(parts[0], Integer.parseInt(parts[1]), parts[2], observedModels);
        }
        ingest = type.getMethod("ingest", int.class, int.class, int.class, long[].class);
        ingestCapacity = type.getMethod("ingestCapacity");
        registerBlock = type
            .getMethod("registerBlock", String.class, int.class, int.class, boolean.class, String.class);
        registerBiome = type.getMethod("registerBiome", int.class);
        draw = type.getMethod(
            "render",
            float[].class,
            float[].class,
            double.class,
            double.class,
            double.class,
            int.class,
            float.class);
        prepare = type.getMethod("prepare", draw.getParameterTypes());
        debug = type.getMethod("debug");
        type.getMethod("start", int.class, int.class)
            .invoke(runtime, mc.gameSettings.renderDistanceChunks, mc.gameSettings.mipmapLevels);
        type.getMethod("setDistance", int.class)
            .invoke(runtime, distanceChunks);
        world.addWorldAccess(changes);
        LOG.info("Original Voxy renderer started using world database {}", database);
    }

    @SubscribeEvent
    public void tick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) return;
        if (world != null && world != mc.theWorld) stop();
        if (!enabled || failure != null || mc.theWorld == null || mc.thePlayer == null || mc.isGamePaused()) return;
        try {
            if (runtime == null) start();
            if (shaderPipeline != ShaderHooks.activePipeline()) {
                stop(true);
                start();
            }
            if (++ticks % 5 == 1) {
                scan();
            }
            if (captureTimeThisFrame < FRAME_CAPTURE_NANOS) {
                long begin = System.nanoTime();
                captureUntil(begin + FRAME_CAPTURE_NANOS - captureTimeThisFrame);
                captureTimeThisFrame += System.nanoTime() - begin;
            }
        } catch (Exception | LinkageError error) {
            fail(error);
        }
    }

    private void captureUntil(long deadline) throws Exception {
        for (int count = 0; count < 128 && System.nanoTime() < deadline; count++) {
            if (!observedModels.hasWriteCapacity() || (Integer) ingestCapacity.invoke(runtime) == 0) return;
            if (active == null) {
                if (preferChanges) active = takeChanged();
                if (active == null) {
                    CaptureQueue.Work<ObservedChunk> work = queue.poll();
                    if (work != null) active = new PendingCapture(work.value, work.section, false, work.last);
                    else if (!preferChanges) active = takeChanged();
                }
                if (active == null) return;
                preferChanges = !active.update;
            }
            if (!capture(active, deadline)) return;
            if (active.last && !queue.contains(active.key)
                && world.getChunkFromChunkCoords(active.source.chunk.xPosition, active.source.chunk.zPosition)
                    == active.source.chunk)
                captured.put(active.key, ticks);
            active = null;
            sections++;
        }
    }

    void changed(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        if (minX > maxX || minY > maxY || minZ > maxZ || (long) maxX - minX > 2048 || (long) maxZ - minZ > 2048) return;
        int firstX = minX >> 4, lastX = maxX >> 4, firstY = minY >> 4, lastY = maxY >> 4;
        int firstZ = minZ >> 4, lastZ = maxZ >> 4;
        int expandedFirstY = Math.max(0, (int) (((long) minY - 1) >> 4));
        int expandedLastY = Math.min(15, (int) (((long) maxY + 1) >> 4));
        if (expandedFirstY > expandedLastY) return;
        synchronized (dirty) {
            long padding = contextBorders.isEmpty() && active == null ? 0 : 1;
            int fromX = (int) ((minX - padding) >> 4), toX = (int) ((maxX + padding) >> 4);
            int fromZ = (int) ((minZ - padding) >> 4), toZ = (int) ((maxZ + padding) >> 4);
            for (int z = fromZ; z <= toZ; z++) {
                int dz = z < firstZ ? 1 : z > lastZ ? -1 : 0;
                for (int x = fromX; x <= toX; x++) {
                    int dx = x < firstX ? 1 : x > lastX ? -1 : 0;
                    long key = LodChunk.key(x, z);
                    int mask = ObservedChunk
                        .changedSections(contextBorders.get(key), dx, dz, firstY, lastY, expandedFirstY, expandedLastY);
                    // The active section has not published all its border dependencies yet.
                    if (active != null && active.key == key
                        && active.sy >= expandedFirstY
                        && active.sy <= expandedLastY) mask |= 1 << active.sy;
                    if (mask != 0) {
                        // Account for neighboring light samples, connections and diagonal texture rules.
                        // Uncached sections still go through a complete capture.
                        for (int bits = mask; bits != 0; bits &= bits - 1) {
                            int sy = Integer.numberOfTrailingZeros(bits);
                            RecentSection section = recent.get(sectionKey(x, sy, z));
                            if (section != null && section.changed != SectionCapture.FULL) {
                                SectionCapture.Region area = new SectionCapture.Region(
                                    minX - x * 16 - 1,
                                    Math.max(-1, minY) - sy * 16 - 1,
                                    minZ - z * 16 - 1,
                                    maxX - x * 16 + 1,
                                    Math.min(256, maxY) - sy * 16 + 1,
                                    maxZ - z * 16 + 1);
                                section.changed = section.changed == null ? area : section.changed.union(area);
                            }
                        }
                        markSections(key, mask);
                    }
                }
            }
        }
    }

    private void markSections(long key, int mask) {
        if (queue.changed(key, mask)) return;
        if (!captured.containsKey(key)) {
            // poll() has removed the last section from the queue while it is still being captured.
            if (active != null && active.key == key) queue.offer(key, active.source, mask, mask);
            return;
        }
        Integer previous = dirty.get(key);
        if (previous != null || dirty.size() < 4096) dirty.put(key, mask | (previous == null ? 0 : previous));
    }

    private void neighborArrived(Chunk chunk) {
        synchronized (dirty) {
            for (int dz = -1; dz <= 1; dz++) for (int dx = -1; dx <= 1; dx++) {
                if (dx == 0 && dz == 0) continue;
                long key = LodChunk.key(chunk.xPosition - dx, chunk.zPosition - dz);
                int[] missing = missingBorders.get(key);
                int slot = 4 + dx + dz * 3;
                // A replacement packet may change a previously visible neighbor as well as supply missing data.
                int mask = ObservedChunk.changedSections(contextBorders.get(key), dx, dz, 0, 15, 0, 15);
                if (active != null && active.key == key) mask |= 1 << active.sy;
                if (missing != null) {
                    mask |= missing[slot];
                    missing[slot] = 0;
                }
                if (mask != 0) {
                    for (int bits = mask; bits != 0; bits &= bits - 1) {
                        RecentSection section = recent.get(
                            sectionKey(
                                chunk.xPosition - dx,
                                Integer.numberOfTrailingZeros(bits),
                                chunk.zPosition - dz));
                        if (section != null) section.changed = SectionCapture.FULL;
                    }
                    markSections(key, mask);
                }
            }
        }
    }

    private PendingCapture takeChanged() {
        long key;
        int sy;
        synchronized (dirty) {
            if (dirty.isEmpty()) return null;
            Map.Entry<Long, Integer> entry = dirty.entrySet()
                .iterator()
                .next();
            key = entry.getKey();
            sy = Integer.numberOfTrailingZeros(entry.getValue());
            int remaining = entry.getValue() & ~(1 << sy);
            if (remaining == 0) dirty.remove(key);
            else entry.setValue(remaining);
        }
        int x = (int) (key >> 32), z = (int) key;
        if (!world.getChunkProvider()
            .chunkExists(x, z)) return null;
        Chunk chunk = world.getChunkFromChunkCoords(x, z);
        return chunk instanceof EmptyChunk ? null
            : new PendingCapture(new ObservedChunk(chunk, world), sy, true, false);
    }

    private void scan() {
        int cx = MathHelper.floor_double(mc.thePlayer.posX) >> 4;
        int cz = MathHelper.floor_double(mc.thePlayer.posZ) >> 4;
        int radius = Math.max(8, mc.gameSettings.renderDistanceChunks + 2);
        for (int ring = 0; ring <= radius; ring++)
            for (int z = -ring; z <= ring; z++) for (int x = -ring; x <= ring; x++) {
                if (Math.max(Math.abs(x), Math.abs(z)) != ring) continue;
                long key = LodChunk.key(cx + x, cz + z);
                Long last = captured.get(key);
                if (queue.contains(key) || (active != null && active.key == key)
                    || last != null
                    || !world.getChunkProvider()
                        .chunkExists(cx + x, cz + z))
                    continue;
                Chunk chunk = world.getChunkFromChunkCoords(cx + x, cz + z);
                if (chunk instanceof EmptyChunk) continue;
                enqueue(chunk);
            }
    }

    private void enqueue(Chunk chunk) {
        long key = LodChunk.key(chunk.xPosition, chunk.zPosition);
        if (chunk instanceof EmptyChunk || queue.contains(key)) return;
        int preferred = 0;
        net.minecraft.world.chunk.storage.ExtendedBlockStorage[] storage = chunk.getBlockStorageArray();
        for (int sy = 0; sy < 16; sy++) if (storage[sy] != null && !storage[sy].isEmpty()) preferred |= 1 << sy;
        queue.offer(key, new ObservedChunk(chunk, world), 65535, preferred);
    }

    public static void chunkReceived(Chunk chunk) {
        ModernTerrain terrain = INSTANCE;
        if (terrain.runtime == null || chunk.worldObj != terrain.world) return;
        long key = LodChunk.key(chunk.xPosition, chunk.zPosition);
        if (terrain.active != null && terrain.active.key == key) terrain.active = null;
        terrain.forgetSections(chunk);
        terrain.neighborArrived(chunk);
        int preferred = 0;
        net.minecraft.world.chunk.storage.ExtendedBlockStorage[] storage = chunk.getBlockStorageArray();
        for (int sy = 0; sy < 16; sy++) if (storage[sy] != null && !storage[sy].isEmpty()) preferred |= 1 << sy;
        terrain.queue.offer(key, new ObservedChunk(chunk, terrain.world), 65535, preferred);
    }

    @SubscribeEvent
    public void chunkUnloaded(net.minecraftforge.event.world.ChunkEvent.Unload event) {
        if (runtime != null && event.world == world) {
            // The provider can remove the chunk immediately after this event. Retain its received
            // data until our client-thread capture finishes, even when flying or teleporting away.
            long key = LodChunk.key(event.getChunk().xPosition, event.getChunk().zPosition);
            if (!captured.containsKey(key)) enqueue(event.getChunk());
            synchronized (dirty) {
                Integer changed = dirty.remove(key);
                if (changed != null) queue.offer(key, new ObservedChunk(event.getChunk(), world), changed, changed);
                contextBorders.remove(key);
                missingBorders.remove(key);
            }
            captured.remove(key);
            forgetSections(event.getChunk());
        }
    }

    private void forgetSections(Chunk chunk) {
        synchronized (dirty) {
            for (int sy = 0; sy < 16; sy++) recent.remove(sectionKey(chunk.xPosition, sy, chunk.zPosition));
        }
    }

    private static long sectionKey(int cx, int sy, int cz) {
        return ((long) cx << 32) | (((long) cz & 0xfffffffL) << 4) | sy;
    }

    private static final class RecentSection {

        final Chunk chunk;
        long[] data;
        SectionCapture.Region changed;

        RecentSection(Chunk chunk, long[] data) {
            this.chunk = chunk;
            this.data = data;
        }
    }

    private final class PendingCapture {

        final ObservedChunk source;
        final int sy;
        final long key, section;
        final boolean update, last;
        final SectionCapture cells;

        PendingCapture(ObservedChunk source, int sy, boolean update, boolean last) {
            this.source = source;
            this.sy = sy;
            this.update = update;
            this.last = last;
            key = LodChunk.key(source.chunk.xPosition, source.chunk.zPosition);
            section = sectionKey(source.chunk.xPosition, sy, source.chunk.zPosition);
            synchronized (dirty) {
                RecentSection prior = recent.getAndMoveToLast(section);
                if (prior != null && prior.chunk != source.chunk) {
                    recent.remove(section);
                    prior = null;
                }
                cells = new SectionCapture(
                    prior != null && update ? prior.changed : null,
                    prior == null ? null : prior.data);
                if (prior != null) prior.changed = null;
            }
            source.prepare();
        }
    }

    private boolean capture(PendingCapture work, long deadline) throws Exception {
        ObservedChunk observed = work.source;
        int sy = work.sy;
        Chunk chunk = observed.chunk;
        SectionCapture cells = work.cells;
        boolean empty = chunk.getBlockStorageArray()[sy] == null;
        do {
            int x = cells.x, z = cells.z;
            int wx = chunk.xPosition * 16 + x, wz = chunk.zPosition * 16 + z;
            int biome = observed.getBiomeGenForCoords(wx, wz).biomeID;
            Integer biomeId = biomes.get(biome);
            if (biomeId == null) {
                biomeId = (Integer) registerBiome.invoke(runtime, biome);
                biomes.put(biome, biomeId);
            }
            if (empty) {
                long air = LegacyMapper.pack(
                    0,
                    biomeId,
                    observed.light(EnumSkyBlock.Sky, wx, sy * 16, wz),
                    observed.light(EnumSkyBlock.Block, wx, sy * 16, wz));
                for (int y = cells.region.minY; y <= cells.region.maxY; y++) cells.put(x + 16 * (z + 16 * y), air);
            } else for (int y = cells.region.minY; y <= cells.region.maxY; y++) {
                int wy = sy * 16 + y;
                Block block = chunk.getBlock(x, wy, z);
                int id = 0;
                boolean air = block == Blocks.air;
                int opacity = air ? 0
                    : (block.getMaterial()
                        .isOpaque() ? 15 : 0);
                if (!air && !unsafeProperties.contains(block)) try {
                    air = block.isAir(observed, wx, wy, wz);
                    opacity = Math.max(0, Math.min(15, block.getLightOpacity(observed, wx, wy, wz)));
                } catch (RuntimeException | LinkageError error) {
                    unsafeProperties.add(block);
                    LOG.warn(
                        "Using static block properties for {} after a mod callback failed; capture continues",
                        Block.blockRegistry.getNameForObject(block),
                        error);
                }
                if (!air) {
                    int meta = chunk.getBlockMetadata(x, wy, z);
                    CapturedBlock type = states.get(block);
                    if (type == null) {
                        type = new CapturedBlock(block);
                        states.put(block, type);
                    }
                    id = type.resolve(meta, opacity, observed, wx, wy, wz);
                }
                int sky = world.provider.hasNoSky ? 0 : chunk.getSavedLightValue(EnumSkyBlock.Sky, x, wy, z);
                int light = chunk.getSavedLightValue(EnumSkyBlock.Block, x, wy, z);
                if (block.getUseNeighborBrightness()) {
                    for (int[] offset : LIGHT_NEIGHBORS) {
                        sky = Math
                            .max(sky, observed.light(EnumSkyBlock.Sky, wx + offset[0], wy + offset[1], wz + offset[2]));
                        light = Math.max(
                            light,
                            observed.light(EnumSkyBlock.Block, wx + offset[0], wy + offset[1], wz + offset[2]));
                    }
                }
                cells.put(x + 16 * (z + 16 * y), LegacyMapper.pack(id, biomeId, sky, light));
            }
            if (!cells.advanceColumn()) break;
            if (System.nanoTime() >= deadline) return false;
        } while (true);
        recordBorders(observed, sy, cells.region != SectionCapture.FULL);
        long[] data = cells.changedData();
        if (data != null) {
            ingest.invoke(runtime, chunk.xPosition, sy, chunk.zPosition, data);
            synchronized (dirty) {
                RecentSection prior = recent.get(work.section);
                if (prior != null && prior.chunk == chunk) prior.data = data;
                else if (work.update && world.getChunkFromChunkCoords(chunk.xPosition, chunk.zPosition) == chunk) {
                    if (recent.size() >= 256) recent.removeFirst();
                    recent.put(work.section, new RecentSection(chunk, data));
                }
            }
        }
        return true;
    }

    private void recordBorders(ObservedChunk observed, int sy, boolean partial) {
        Chunk chunk = observed.chunk;
        long key = LodChunk.key(chunk.xPosition, chunk.zPosition);
        synchronized (dirty) {
            int[] borders = contextBorders.get(key);
            if (borders == null && observed.contextBorders == 0 && observed.missingNeighbors == 0) return;
            // A queued observation can finish after unload, or after another chunk has replaced its coordinates.
            if (!world.getChunkProvider()
                .chunkExists(chunk.xPosition, chunk.zPosition)
                || world.getChunkFromChunkCoords(chunk.xPosition, chunk.zPosition) != chunk) return;
            if (borders == null && observed.contextBorders != 0) contextBorders.put(key, borders = new int[16]);
            if (borders != null) borders[sy] = (partial ? borders[sy] : 0) | observed.contextBorders;
            if (observed.missingNeighbors != 0) {
                int[] missing = missingBorders.computeIfAbsent(key, ignored -> new int[9]);
                for (int bit = observed.missingNeighbors; bit != 0; bit &= bit - 1)
                    missing[Integer.numberOfTrailingZeros(bit)] |= 1 << sy;
            }
        }
    }

    private static final class ModelIds {

        final String appearance;
        final Int2IntOpenHashMap ids = new Int2IntOpenHashMap();

        ModelIds(String appearance) {
            this.appearance = appearance;
            ids.defaultReturnValue(-1);
        }
    }

    private final class CapturedBlock {

        final Block block;
        final String name;
        final boolean connections;
        final ModelIds ordinary = new ModelIds("");
        Map<String, ModelIds> variants;

        CapturedBlock(Block block) {
            this.block = block;
            name = Block.blockRegistry.getNameForObject(block);
            connections = VisualConnections.handles(block);
        }

        int resolve(int meta, int opacity, ObservedChunk source, int x, int y, int z) throws Exception {
            boolean textured = ConnectedTextures.applies(block, meta);
            String shape = connections ? VisualConnections.variant(block, meta, source, x, y, z) : null;
            if (shape != null || textured) source.contextBorders |= ObservedChunk.borderDirections(x, y, z);
            String texture = textured ? ConnectedTextures.signature(block, meta, source, x, y, z) : "";
            ModelIds model = ordinary;
            if (shape != null || !texture.isEmpty()) {
                String signature = shape == null ? "t:" + texture : texture.isEmpty() ? shape : shape + "#" + texture;
                if (variants == null) variants = new HashMap<String, ModelIds>();
                model = variants.get(signature);
                if (model == null) {
                    String appearance = UUID.nameUUIDFromBytes(signature.getBytes(StandardCharsets.UTF_8))
                        .toString();
                    variants.put(signature, model = new ModelIds(appearance));
                }
            }
            int key = (opacity << 16) | meta;
            int known = model.ids.get(key);
            if (known >= 0) return known;
            if (known < -1 && source.getTileEntity(x, y, z) == null) return ~known;

            String modelName = LegacyModelInputs.modelName(name, model.appearance);
            boolean needsTile = LegacyModelInputs.needsTile(block, meta);
            boolean hasModel = LegacyModelInputs.hasObservation(modelName, meta);
            if (model != ordinary || (needsTile && source.getTileEntity(x, y, z) != null)) {
                if (!hasModel)
                    LegacyModelInputs.captureObserved(modelName, block, meta, source, x, y, z, observedModels);
                hasModel = true;
            } else LegacyModelInputs.capture(block, meta);
            int id = (Integer) registerBlock.invoke(
                runtime,
                name,
                meta,
                opacity,
                LegacyModelInputs.needsNewBake(modelName, meta),
                model.appearance);
            model.ids.put(key, needsTile && !hasModel ? ~id : id);
            return id;
        }
    }

    @SubscribeEvent
    public void fog(EntityViewRenderEvent.RenderFogEvent event) {
        if (runtime != null && enabled
            && failure == null
            && ShaderHooks.activePipeline() == null
            && event.fogMode >= 0
            && !LegacyTerrainRenderer.hasEnvironmentalFog(event.entity)) {
            GL11.glFogf(GL11.GL_FOG_START, distanceChunks * 12);
            GL11.glFogf(GL11.GL_FOG_END, distanceChunks * 16);
        }
    }

    @SubscribeEvent
    public void render(RenderWorldLastEvent event) {
        if (!renderedThisFrame && runtime != null && failure == null)
            fail(new IllegalStateException("The Voxy handoff before particles and weather did not run"));
    }

    @SubscribeEvent
    public void renderTick(TickEvent.RenderTickEvent event) {
        ShaderHooks.partialTick = event.renderTickTime;
        if (event.phase == TickEvent.Phase.START) {
            renderedThisFrame = false;
            captureTimeThisFrame = 0;
        }
    }

    public static void beforeWorldEffects(float partialTicks) {
        if (ShaderHooks.shadowPass()) return;
        INSTANCE.renderedThisFrame = true;
        INSTANCE.drawTerrain(partialTicks);
    }

    public static void prepareShaderFrame() {
        // Angelica updates shader uniforms immediately after this hook. Publish this frame's
        // Voxy projection first so reconstruction/TAA never use the previous camera transform.
        if (!ShaderHooks.shadowPass()) INSTANCE.drawTerrain(ShaderHooks.partialTick, true);
    }

    private void drawTerrain(float partialTicks) {
        drawTerrain(partialTicks, false);
    }

    private void drawTerrain(float partialTicks, boolean prepareOnly) {
        if (runtime == null || failure != null || !enabled) return;
        try {
            // Shader menus pause client ticks while continuing to render. Angelica can delete
            // the old targets immediately, so neither preparation nor drawing may use them.
            if (shaderPipeline != ShaderHooks.activePipeline()) {
                stop(true);
                start();
            }
            EntityLivingBase camera = mc.renderViewEntity;
            if (camera == null) return;
            if (ShaderHooks.activePipeline() == null && LegacyTerrainRenderer.hasEnvironmentalFog(camera)) return;
            matrixBuffer.clear();
            GL11.glGetFloat(GL11.GL_PROJECTION_MATRIX, matrixBuffer);
            matrixBuffer.get(projection);
            matrixBuffer.clear();
            GL11.glGetFloat(GL11.GL_MODELVIEW_MATRIX, matrixBuffer);
            matrixBuffer.get(modelView);
            float p = partialTicks;
            (prepareOnly ? prepare : draw).invoke(
                runtime,
                projection,
                modelView,
                camera.lastTickPosX + (camera.posX - camera.lastTickPosX) * p,
                camera.lastTickPosY + (camera.posY - camera.lastTickPosY) * p,
                camera.lastTickPosZ + (camera.posZ - camera.lastTickPosZ) * p,
                mc.gameSettings.renderDistanceChunks,
                p);
        } catch (Exception | LinkageError error) {
            fail(error);
        }
    }

    @SubscribeEvent
    public void overlay(RenderGameOverlayEvent.Text event) {
        if (!enabled || (!hud && !mc.gameSettings.showDebugInfo)) return;
        event.left.add(status());
        if (runtime != null && failure == null && mc.gameSettings.showDebugInfo) try {
            event.left.add((String) debug.invoke(runtime));
        } catch (Exception error) {
            LOG.debug("Voxy debug unavailable", error);
        }
    }

    private void fail(Throwable error) {
        net.rasanovum.roxy.legacy.loader.SupportReport.failure(error);
        failure = LoadDiagnostics.describe(error);
        LOG.error("Original Voxy renderer disabled", error);
        stop();
        if (mc.thePlayer != null)
            mc.thePlayer.addChatMessage(new ChatComponentText("Voxy modern renderer disabled: " + failure));
    }

    private void stop() {
        stop(false);
    }

    private void stop(boolean preserveObservations) {
        if (world != null) world.removeWorldAccess(changes);
        if (active != null && preserveObservations && !queue.changed(active.key, 1 << active.sy))
            queue.offer(active.key, active.source, 1 << active.sy, 1 << active.sy);
        active = null;
        captureTimeThisFrame = 0;
        synchronized (dirty) {
            recent.clear();
        }
        try {
            if (runtime != null && close != null) close.invoke(runtime);
        } catch (Exception error) {
            LOG.error("Voxy shutdown failed", error);
        }
        runtime = null;
        // A shader or resource reload reopens the same cache and can read queued atlas-relative
        // snapshots immediately. Drain the writer when actually leaving this world.
        if (!preserveObservations && observedModels != null) {
            observedModels.close();
            observedModels = null;
        }
        LegacyModelInputs.clear();
        world = null;
        states.clear();
        unsafeProperties.clear();
        biomes.clear();
        if (!preserveObservations) {
            observedWorld = null;
            queue.clear();
            captured.clear();
            synchronized (dirty) {
                missingBorders.clear();
                contextBorders.clear();
                dirty.clear();
            }
            sections = 0;
            ticks = 0;
        }
        if (loader != null && System.getProperty("roxy.developmentBridgeJar") != null) {
            try {
                loader.close();
            } catch (Exception error) {
                LOG.warn("Voxy loader close failed", error);
            }
            loader = null;
        }
    }

    public void onResourceManagerReload(IResourceManager manager) {
        stop(world != null && world == mc.theWorld);
        // Re-evaluate the visible terrain against the new pack's connection rules.
        captured.clear();
        synchronized (dirty) {
            contextBorders.clear();
        }
        ConnectedTextures.clear();
        LegacyModelInputs.clear();
    }

    @SubscribeEvent
    public void unload(net.minecraftforge.event.world.WorldEvent.Unload event) {
        if (event.world == world || event.world == observedWorld) stop();
    }
}
