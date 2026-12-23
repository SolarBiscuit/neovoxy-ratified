package me.cortex.voxy.client.compat.xaero;

import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import me.cortex.voxy.client.VoxyClientInstance;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.distantgen.GeneratedChunkSet;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;
import me.cortex.voxy.commonImpl.VoxyCommon;
import me.cortex.voxy.commonImpl.WorldIdentifier;
import net.minecraft.Util;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraft.world.level.chunk.EmptyLevelChunk;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Fills Xaero's World Map (and the minimap, which draws from it) from every LOD the client has: generated, streamed
 * by Voxy Server Side, ingested during normal play, imported, or left from older sessions. Works in singleplayer and
 * on servers, for any World Map map (world save, multiplayer, multiworld).
 * <p>
 * A background thread walks every LOD 0 section in Voxy's storage for the current dimension, nearest first, and turns
 * each chunk into map pixels ({@link LodTileExtractor}). The client thread then writes those pixels only into map tiles
 * World Map does not have yet, loading map regions as needed, and rebuilds the touched textures; World Map saves them
 * like tiles it wrote itself. Chunks already on the map, or loaded around the player (World Map writes those from the
 * real chunk), are left alone. Filled chunks are remembered per Voxy world and World Map map.
 * <p>
 * The commit / region-load ladder follows Voxy Server Side's Xaero map bridge (dev.xantha.vss.compat.XaeroMapCompat,
 * MIT License, Copyright (c) Xantha). World Map is an optional dependency accessed through method handles; if its
 * internals differ this disables itself.
 */
public final class XaeroLodMapWriter {
    public static final XaeroLodMapWriter INSTANCE = new XaeroLodMapWriter();

    private static final int MAIN_LAYER = Integer.MAX_VALUE;
    // Tiles extracted but not yet written or dropped (scan queue + per-region waiting queues); the scanner waits above this
    private static final int MAX_PENDING_TILES = 4096;
    private static final int MAX_INTAKE_PER_TICK = 512;
    private static final int MAX_COMMITS_PER_TICK = 64;
    private static final long COMMIT_BUDGET_NS = 2_000_000L;
    private static final long REBUILD_BUDGET_NS = 3_000_000L;
    private static final int MAX_LOADS_IN_FLIGHT = 8;
    private static final int MAX_REGION_DEFERRALS = 200;
    // A touched tile chunk's texture is rebuilt once all 16 tiles are in, or after this many idle / total ticks
    private static final int REBUILD_IDLE_TICKS = 10;
    private static final int REBUILD_MAX_DEFER_TICKS = 80;
    private static final long RESCAN_INTERVAL_MS = 120_000L;
    // Rescans wait at least this many times as long as the last scan's own work took
    private static final int RESCAN_COST_FACTOR = 10;
    // Keys walked between checks for a stop or a Voxy shutdown during the storage walk
    private static final int ITERATE_CHECK_INTERVAL = 4096;
    private static final long SAVE_INTERVAL_MS = 60_000L;
    private static final String REASON = "voxy lod map";
    // Coarsest LOD level drawn onto the map: LOD 4 voxels are 16 blocks (one chunk), coarser ones would be blotchy
    private static final int MAX_MAP_LOD_LEVEL = 4;

    private Handles h;
    private boolean disabled;
    private int consecutiveFailures;

    // ---- client thread ----
    private Session session;
    // Tiles waiting to be written, grouped by map region (32x32 chunks)
    private final Long2ObjectLinkedOpenHashMap<RegionQueue> waiting = new Long2ObjectLinkedOpenHashMap<>();
    private final LinkedHashMap<Object, PendingRebuild> rebuilds = new LinkedHashMap<>();
    private long ticks;
    private long written;
    private long alreadyOnMap;

    // ---- shared with the scan thread ----
    private volatile int playerChunkX, playerChunkZ;
    private volatile int queued;

    private XaeroLodMapWriter() {
    }

    /** Chunks waiting to be written to the map, for the HUD. */
    public int queuedChunks() {
        return this.queued;
    }

    public String describe() {
        if (this.disabled) return "LOD map writer disabled (unrecognised Xaero's World Map internals or repeated errors, see log)";
        var session = this.session;
        if (session == null) return "LOD map writer idle";
        return "LOD map writer: " + this.queued + " chunks queued, " + this.written + " written, "
                + this.alreadyOnMap + " already on the map, " + session.filledCount() + " filled in total, "
                + session.coarseCount() + " from coarse LODs (replaced once LOD 0 data exists)";
    }

    /** Forgets which chunks were filled for the current map so every LOD is offered again. */
    public void requestReset() {
        var session = this.session;
        if (session != null) session.resetRequested = true;
    }

    private static final class RegionQueue {
        final ArrayDeque<LodTileExtractor.PreparedTile> tiles = new ArrayDeque<>();
        int deferrals;
    }

    private static final class PendingRebuild {
        final Object region;
        final Object tileChunk;
        final int localX, localZ;
        final long firstTick;
        long lastTick;
        int touched;

        PendingRebuild(Object region, Object tileChunk, int localX, int localZ, long tick) {
            this.region = region;
            this.tileChunk = tileChunk;
            this.localX = localX;
            this.localZ = localZ;
            this.firstTick = tick;
            this.lastTick = tick;
        }
    }

    private enum Outcome { COMMITTED, ALREADY_ON_MAP, DEFERRED, AWAITING_LOAD, LOAD_IN_FLIGHT }

    /** Thrown out of the storage walk to abandon it; the backend's iterator is closed by its try-with-resources. */
    private static final class ScanAborted extends RuntimeException {
        ScanAborted() {
            super(null, null, false, false);
        }
    }

    /** One Voxy world + World Map map pairing, with its scan thread and filled-chunk set. */
    private final class Session {
        final String key;
        final Object processor;
        final ResourceKey<?> dimension;
        final WorldEngine engine;
        final Path file;
        private final GeneratedChunkSet filled;
        // Chunks written from coarse LOD levels only (SeedGen's distant rings): LOD 0 data may still replace them.
        // Guarded by the filled set's lock, saved next to it
        private final GeneratedChunkSet coarse;
        final Path coarseFile;
        final int worldBottomY, worldTopY;
        volatile boolean stopped;
        volatile boolean resetRequested;
        boolean dirty;
        long lastSave = System.currentTimeMillis();
        final Thread scanner;
        // Tiles from this session's scanner only: a scanner still running after its session closed cannot reach a newer one
        final ConcurrentLinkedQueue<LodTileExtractor.PreparedTile> ready = new ConcurrentLinkedQueue<>();
        // Tiles in ready plus the client's waiting queues; the client decrements as it writes or drops them
        final AtomicInteger pendingTiles = new AtomicInteger();
        // ---- scan thread ----
        // Reused section copies, one per LOD section height, and the per-column view handed to LodColumn, per LOD level
        private final long[][][] sectionScratch = new long[MAX_MAP_LOD_LEVEL + 1][][];
        private final long[][][] columnView = new long[MAX_MAP_LOD_LEVEL + 1][][];

        Session(String key, Object processor, ResourceKey<?> dimension, WorldEngine engine, Path file, GeneratedChunkSet filled,
                Path coarseFile, GeneratedChunkSet coarse, int worldBottomY, int worldTopY) {
            this.key = key;
            this.processor = processor;
            this.dimension = dimension;
            this.engine = engine;
            this.file = file;
            this.filled = filled;
            this.coarseFile = coarseFile;
            this.coarse = coarse;
            this.worldBottomY = worldBottomY;
            this.worldTopY = worldTopY;
            this.scanner = new Thread(this::scanLoop, "NeoVoxy Xaero LOD map scan");
            this.scanner.setDaemon(true);
            this.scanner.setPriority(Thread.MIN_PRIORITY);
        }

        boolean isFilled(int cx, int cz) {
            synchronized (this.filled) {
                return this.filled.contains(cx, cz);
            }
        }

        void markFilled(int cx, int cz) {
            synchronized (this.filled) {
                this.dirty |= this.filled.mark(cx, cz);
            }
        }

        boolean isCoarse(int cx, int cz) {
            synchronized (this.filled) {
                return this.coarse.contains(cx, cz);
            }
        }

        void markCoarse(int cx, int cz) {
            synchronized (this.filled) {
                this.dirty |= this.coarse.mark(cx, cz);
            }
        }

        /** Nothing left to write for this chunk at this LOD level: filled from LOD 0, or (for coarse data) from any. */
        boolean isDone(int cx, int cz, int lodLevel) {
            synchronized (this.filled) {
                return this.filled.contains(cx, cz) || (lodLevel > 0 && this.coarse.contains(cx, cz));
            }
        }

        long filledCount() {
            synchronized (this.filled) {
                return this.filled.size();
            }
        }

        long coarseCount() {
            synchronized (this.filled) {
                return this.coarse.size();
            }
        }

        void save(boolean now) {
            if (this.file == null) return;
            GeneratedChunkSet copy;
            GeneratedChunkSet coarseCopy;
            synchronized (this.filled) {
                if (!this.dirty) return;
                this.dirty = false;
                copy = this.filled.copy();
                coarseCopy = this.coarse.copy();
            }
            this.lastSave = System.currentTimeMillis();
            Runnable write = () -> {
                try {
                    copy.write(this.file);
                    coarseCopy.write(this.coarseFile);
                } catch (Exception e) {
                    Logger.error("Failed to save the Xaero LOD map progress to " + this.file, e);
                }
            };
            if (now) write.run();
            else Util.ioPool().execute(write);
        }

        void stop() {
            this.stopped = true;
            this.scanner.interrupt();
            this.save(false);
        }

        private void scanLoop() {
            try {
                while (!this.stopped) {
                    if (this.resetRequested) {
                        this.resetRequested = false;
                        synchronized (this.filled) {
                            this.filled.clear();
                            this.coarse.clear();
                            this.dirty = true;
                        }
                    }
                    long workNs = this.scanOnce();
                    // Big worlds take long to walk: rescan less often so the walk stays a small share of the time
                    Thread.sleep(Math.max(RESCAN_INTERVAL_MS, workNs / 1_000_000L * RESCAN_COST_FACTOR));
                }
            } catch (InterruptedException ignored) {
            } catch (Throwable t) {
                if (!this.stopped && this.engine.isLive()) Logger.error("Xaero LOD map scan failed", t);
                this.stopped = true;
            }
        }

        /** True once this session closed or Voxy is shutting down (its shutdown waits for our references). */
        private boolean shouldStop() {
            var instance = this.engine.instanceIn;
            return this.stopped || !this.engine.isLive() || (instance != null && !instance.isRunning());
        }

        /**
         * Holds a world reference only while reading: Voxy's shutdown waits for references to drop, and the client
         * thread that drains our queue is the one shutting it down.
         */
        private boolean acquireEngine() {
            if (this.shouldStop() || !this.engine.tryAcquireRef()) {
                this.stopped = true;
                return false;
            }
            // Shutdown may have begun between the check and the acquire
            if (this.shouldStop()) {
                this.releaseEngine();
                this.stopped = true;
                return false;
            }
            return true;
        }

        private void releaseEngine() {
            try {
                this.engine.releaseRef();
            } catch (IllegalStateException freed) {
                this.stopped = true;
            }
        }

        /**
         * Returns the time spent working (not waiting for the client to take tiles), in nanoseconds.
         * <p>
         * LOD 0 first, then the coarser levels for chunks LOD 0 does not cover: Voxy SeedGen (detail by distance) and
         * other distant generators only write coarse levels past their near ring, so a LOD 0 walk alone left most of
         * their terrain off the map.
         */
        private long scanOnce() throws InterruptedException {
            long started = System.nanoTime();
            if (!this.engine.isLive()) {
                this.stopped = true;
                return 0;
            }
            var mapper = this.engine.getMapper();
            if (!this.acquireEngine()) return 0;
            try {
                this.biomes = LodTileExtractor.biomeKeys(mapper);
            } finally {
                this.releaseEngine();
            }
            // Chunks offered by this scan, so a coarse level does not offer what a finer one already did
            LongOpenHashSet offered = new LongOpenHashSet();
            long waitedNs = 0;
            for (int lvl = 0; lvl <= MAX_MAP_LOD_LEVEL && !this.stopped; lvl++) {
                long waited = this.scanLevel(lvl, mapper, offered);
                if (waited < 0) break;
                waitedNs += waited;
            }
            return System.nanoTime() - started - waitedNs;
        }

        private ResourceKey<net.minecraft.world.level.biome.Biome>[] biomes;

        /** Offers every chunk of LOD level {@code lvl} not yet done. Returns the time spent waiting, or -1 to stop. */
        private long scanLevel(int lvl, me.cortex.voxy.common.world.other.Mapper mapper, LongOpenHashSet offered) throws InterruptedException {
            // Every column at this level (32 voxels = 2^(lvl+1) chunks each way) with any stored section
            LongOpenHashSet columnSet = new LongOpenHashSet();
            if (!this.acquireEngine()) return -1;
            try {
                int[] sinceCheck = {0};
                this.engine.storage.iteratePositions(lvl, key -> {
                    if (++sinceCheck[0] >= ITERATE_CHECK_INTERVAL) {
                        sinceCheck[0] = 0;
                        if (this.shouldStop()) throw new ScanAborted();
                    }
                    columnSet.add(ChunkPos.asLong(WorldEngine.getX(key), WorldEngine.getZ(key)));
                });
            } catch (ScanAborted aborted) {
                this.stopped = true;
                return -1;
            } finally {
                this.releaseEngine();
            }
            int chunkShift = lvl + 1;
            int chunksPerSide = 1 << chunkShift;
            long[] columns = columnSet.toLongArray();
            int px = XaeroLodMapWriter.this.playerChunkX - (chunksPerSide >> 1);
            int pz = XaeroLodMapWriter.this.playerChunkZ - (chunksPerSide >> 1);
            it.unimi.dsi.fastutil.longs.LongArrays.quickSort(columns, (a, b) -> Long.compare(
                    distanceSq((ChunkPos.getX(a) << chunkShift) - px, (ChunkPos.getZ(a) << chunkShift) - pz),
                    distanceSq((ChunkPos.getX(b) << chunkShift) - px, (ChunkPos.getZ(b) << chunkShift) - pz)));

            int minLodY = this.worldBottomY >> (5 + lvl);
            int maxLodY = (this.worldTopY - 1) >> (5 + lvl);
            int heights = maxLodY - minLodY + 1;
            if (this.sectionScratch[lvl] == null || this.sectionScratch[lvl].length != heights) {
                this.sectionScratch[lvl] = new long[heights][32 * 32 * 32];
                this.columnView[lvl] = new long[heights][];
            }
            long[][] byY = this.columnView[lvl];
            long waitedNs = 0;
            for (long column : columns) {
                if (this.stopped) return -1;
                int baseX = ChunkPos.getX(column) << chunkShift;
                int baseZ = ChunkPos.getZ(column) << chunkShift;
                if (!this.anyChunkLeft(baseX, baseZ, chunksPerSide, lvl, offered)) continue;
                if (this.pendingTiles.get() >= MAX_PENDING_TILES) {
                    long waitStart = System.nanoTime();
                    while (this.pendingTiles.get() >= MAX_PENDING_TILES) {
                        if (this.stopped) return -1;
                        Thread.sleep(50);
                    }
                    waitedNs += System.nanoTime() - waitStart;
                }
                java.util.Arrays.fill(byY, null);
                if (!this.acquireEngine()) return -1;
                try {
                    for (int y = minLodY; y <= maxLodY; y++) {
                        WorldSection section = this.engine.acquireIfExists(lvl, ChunkPos.getX(column), y, ChunkPos.getZ(column));
                        if (section == null) continue;
                        try {
                            long[] buffer = this.sectionScratch[lvl][y - minLodY];
                            section.copyDataTo(buffer);
                            byY[y - minLodY] = buffer;
                        } finally {
                            section.release();
                        }
                    }
                    //1.47.6: the engine (and so its Mapper) is held until the tiles are extracted: it was released here and
                    // the Mapper read below could race the world closing
                    if (this.biomes.length < mapper.getBiomeEntries().length) {
                        this.biomes = LodTileExtractor.biomeKeys(mapper);
                    }
                    var lod = new LodTileExtractor.LodColumn(byY, minLodY, mapper, this.biomes, lvl);
                    int topY = lod.topY();
                    if (topY == Integer.MIN_VALUE) continue;
                    for (int dz = 0; dz < chunksPerSide; dz++) {
                        for (int dx = 0; dx < chunksPerSide; dx++) {
                            int cx = baseX + dx;
                            int cz = baseZ + dz;
                            if (this.isDone(cx, cz, lvl) || (lvl > 0 && offered.contains(ChunkPos.asLong(cx, cz)))) continue;
                            var tile = LodTileExtractor.extract(lod, dx << 4, dz << 4, cx, cz, this.worldBottomY, this.worldTopY, topY);
                            if (tile == null) continue;
                            offered.add(ChunkPos.asLong(cx, cz));
                            this.pendingTiles.incrementAndGet();
                            this.ready.add(tile);
                        }
                    }
                } finally {
                    this.releaseEngine();
                }
            }
            return waitedNs;
        }

        private boolean anyChunkLeft(int baseX, int baseZ, int chunksPerSide, int lvl, LongOpenHashSet offered) {
            for (int dz = 0; dz < chunksPerSide; dz++) {
                for (int dx = 0; dx < chunksPerSide; dx++) {
                    int cx = baseX + dx;
                    int cz = baseZ + dz;
                    if (!this.isDone(cx, cz, lvl) && (lvl == 0 || !offered.contains(ChunkPos.asLong(cx, cz)))) return true;
                }
            }
            return false;
        }
    }

    private static long distanceSq(long dx, long dz) {
        return dx * dx + dz * dz;
    }

    @SubscribeEvent
    public void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END || this.disabled) return;
        try {
            this.tick();
            this.consecutiveFailures = 0;
        } catch (Throwable t) {
            if (++this.consecutiveFailures >= 5 || t instanceof ReflectiveOperationException || t instanceof LinkageError) {
                this.disabled = true;
                this.closeSession();
                Logger.error("Xaero LOD map writer failed and is disabled until restart", t);
            } else {
                Logger.warn("Xaero LOD map writer error", t);
            }
        }
    }

    /**
     * 1.47.7: the session end (ClientSessionEvents) closes the writer before the instance shuts down. Quitting from a
     * world reached the shutdown with no client tick in between, so the scanner still held the world and the instance
     * logged "Not all worlds shutdown" on every quit with sync on. Waits up to 2 s for the scanner to leave.
     */
    public void onSessionEnd() {
        Session s = this.session;
        this.closeSession();
        if (s != null && s.scanner != Thread.currentThread()) {
            try {
                s.scanner.join(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void closeSession() {
        if (this.session != null) {
            this.session.stop();
            this.session.ready.clear();
            this.session.pendingTiles.set(0);
            this.session = null;
        }
        this.waiting.clear();
        this.rebuilds.clear();
        this.queued = 0;
    }

    private void tick() throws Throwable {
        var minecraft = Minecraft.getInstance();
        ClientLevel level = minecraft.level;
        if (!VoxyConfig.CONFIG.xaeroMapSync || level == null || minecraft.player == null || !XaeroWorldMapSync.isWorldMapLoaded()) {
            this.closeSession();
            return;
        }
        this.ticks++;
        this.playerChunkX = minecraft.player.chunkPosition().x;
        this.playerChunkZ = minecraft.player.chunkPosition().z;
        if (this.h == null) {
            this.h = new Handles();
        }
        var h = this.h;

        Object session = h.getCurrentSession.invoke();
        if (session == null || !(boolean) h.sessionIsUsable.invoke(session)) return;
        Object mp = h.getMapProcessor.invoke(session);
        if (mp == null) return;

        synchronized (h.renderThreadPauseSync.invoke(mp)) {
            if ((boolean) h.isWritingPaused.invoke(mp) || (boolean) h.isWaitingForWorldUpdate.invoke(mp)) return;
            Object saveLoad = h.getMapSaveLoad.invoke(mp);
            if (saveLoad == null || !(boolean) h.isRegionDetectionComplete.invoke(saveLoad)
                    || !(boolean) h.isCurrentMultiworldWritable.invoke(mp)) return;
            Object world = h.getWorld.invoke(mp);
            Object mapWorld = h.getMapWorld.invoke(mp);
            if (world != level || mapWorld == null || (boolean) h.isCurrentMapLocked.invoke(mp)
                    || (boolean) h.isCacheOnlyMode.invoke(mapWorld)) return;
            String worldId = (String) h.getCurrentWorldId.invoke(mp);
            if (worldId == null || (boolean) h.ignoreWorld.invoke(mp, world)) return;
            Object dimensionId;
            synchronized (h.mainStuffSync.invoke(mp)) {
                if (h.mainWorld.invoke(mp) != world) return;
                dimensionId = h.getCurrentDimensionId.invoke(mapWorld);
                if (dimensionId != level.dimension()) return;
            }

            if (!this.ensureSession(mp, worldId, level)) return;
            var s = this.session;

            this.intake(s);
            this.flushRebuilds(mp, s);
            this.drain(mp, saveLoad, level, s);
            this.queued = Math.max(0, s.pendingTiles.get());
            if (System.currentTimeMillis() - s.lastSave > SAVE_INTERVAL_MS) {
                s.save(false);
            }
        }
    }

    private boolean ensureSession(Object mp, String xaeroWorldId, ClientLevel level) throws Throwable {
        var instance = VoxyCommon.getInstance();
        var voxyWorld = WorldIdentifier.of(level);
        if (instance == null || voxyWorld == null) {
            this.closeSession();
            return false;
        }
        String mapKey = xaeroWorldId + '|' + this.h.getCurrentDimension.invoke(mp) + '|' + this.h.getCurrentMWId.invoke(mp);
        String key = voxyWorld.getWorldId() + '|' + mapKey;
        if (this.session != null && this.session.key.equals(key) && this.session.processor == mp && !this.session.stopped) {
            return true;
        }
        this.closeSession();
        WorldEngine engine = instance.getOrCreate(voxyWorld);
        if (engine == null || !engine.isLive()) return false;
        Path file = null;
        Path coarseFile = null;
        GeneratedChunkSet filled = new GeneratedChunkSet();
        GeneratedChunkSet coarse = new GeneratedChunkSet();
        if (instance instanceof VoxyClientInstance clientInstance) {
            //1.47.6: 64 bits of SHA-256 of the map key (a 32-bit hashCode let two maps share a progress file); an old file is
            // renamed once
            String name = voxyWorld.getWorldId() + '-' + mapKeyHash(mapKey);
            Path folder = clientInstance.getStorageBasePath().resolve("xaero_map_sync");
            renameOld(folder, voxyWorld.getWorldId() + '-' + Integer.toHexString(mapKey.hashCode()), name);
            file = folder.resolve(name + ".bin");
            coarseFile = folder.resolve(name + "-coarse.bin");
            try {
                filled = GeneratedChunkSet.read(file);
                coarse = GeneratedChunkSet.read(coarseFile);
            } catch (Exception e) {
                Logger.error("Failed to read the Xaero LOD map progress, starting over", e);
                filled = new GeneratedChunkSet();
                coarse = new GeneratedChunkSet();
            }
        }
        this.session = new Session(key, mp, level.dimension(), engine, file, filled, coarseFile, coarse,
                level.getMinBuildHeight(), level.getMaxBuildHeight());
        this.session.scanner.start();
        Logger.info("Xaero LOD map writer started for " + level.dimension().location() + " (" + filled.size()
                + " chunks already filled, " + coarse.size() + " from coarse LODs)");
        return true;
    }

    private static String mapKeyHash(String key) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(key.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest, 0, 8);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void renameOld(Path folder, String oldName, String newName) {
        for (String suffix : new String[]{".bin", "-coarse.bin"}) {
            Path old = folder.resolve(oldName + suffix);
            Path now = folder.resolve(newName + suffix);
            try {
                if (java.nio.file.Files.exists(old) && !java.nio.file.Files.exists(now)) java.nio.file.Files.move(old, now);
            } catch (java.io.IOException e) {
                Logger.warn("Could not rename the Xaero LOD map progress " + old + ": " + e.getMessage());
            }
        }
    }

    private void intake(Session s) {
        for (int i = 0; i < MAX_INTAKE_PER_TICK; i++) {
            var tile = s.ready.poll();
            if (tile == null) break;
            long regionKey = ChunkPos.asLong(tile.chunkX() >> 5, tile.chunkZ() >> 5);
            var queue = this.waiting.get(regionKey);
            if (queue == null) {
                queue = new RegionQueue();
                this.waiting.put(regionKey, queue);
            }
            queue.tiles.addLast(tile);
        }
    }

    private boolean loadedOnClient(ClientLevel level, int chunkX, int chunkZ) {
        // World Map's own writer handles a chunk once it and its neighbours are loaded on the client
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                var chunk = level.getChunk(chunkX + dx, chunkZ + dz, ChunkStatus.FULL, false);
                if (chunk == null || chunk instanceof EmptyLevelChunk) return false;
            }
        }
        return true;
    }

    private void drain(Object mp, Object saveLoad, ClientLevel level, Session s) throws Throwable {
        if (this.waiting.isEmpty()) return;
        long start = System.nanoTime();
        int commits = 0;
        int loadsInFlight = 0;
        List<Long> loadCandidates = new ArrayList<>();
        var it = this.waiting.long2ObjectEntrySet().fastIterator();
        regions:
        while (it.hasNext()) {
            var entry = it.next();
            long regionKey = entry.getLongKey();
            var queue = entry.getValue();
            while (!queue.tiles.isEmpty()) {
                if (commits >= MAX_COMMITS_PER_TICK || System.nanoTime() - start > COMMIT_BUDGET_NS) break regions;
                var tile = queue.tiles.peekFirst();
                if (s.isDone(tile.chunkX(), tile.chunkZ(), tile.lodLevel()) || this.loadedOnClient(level, tile.chunkX(), tile.chunkZ())) {
                    queue.tiles.pollFirst();
                    s.pendingTiles.decrementAndGet();
                    continue;
                }
                //LOD 0 replaces what this writer drew from coarse data; anything else on the map is left alone
                boolean replaceCoarse = tile.lodLevel() == 0 && s.isCoarse(tile.chunkX(), tile.chunkZ());
                Outcome outcome = this.commit(mp, tile, replaceCoarse);
                switch (outcome) {
                    case COMMITTED -> {
                        queue.tiles.pollFirst();
                        s.pendingTiles.decrementAndGet();
                        if (tile.lodLevel() == 0) {
                            s.markFilled(tile.chunkX(), tile.chunkZ());
                        } else {
                            s.markCoarse(tile.chunkX(), tile.chunkZ());
                        }
                        this.written++;
                        commits++;
                    }
                    case ALREADY_ON_MAP -> {
                        queue.tiles.pollFirst();
                        s.pendingTiles.decrementAndGet();
                        s.markFilled(tile.chunkX(), tile.chunkZ());
                        this.alreadyOnMap++;
                    }
                    case DEFERRED -> {
                        if (++queue.deferrals > MAX_REGION_DEFERRALS) {
                            s.pendingTiles.addAndGet(-queue.tiles.size());
                            queue.tiles.clear();//Offered again on the next scan
                        }
                        continue regions;
                    }
                    case AWAITING_LOAD -> {
                        loadCandidates.add(regionKey);
                        continue regions;
                    }
                    case LOAD_IN_FLIGHT -> {
                        loadsInFlight++;
                        continue regions;
                    }
                }
            }
            if (queue.tiles.isEmpty()) it.remove();
        }

        int budget = MAX_LOADS_IN_FLIGHT - loadsInFlight;
        for (int i = 0; i < loadCandidates.size() && budget > 0; i++) {
            long key = loadCandidates.get(i);
            if (this.requestRegionLoad(mp, saveLoad, ChunkPos.getX(key), ChunkPos.getZ(key))) budget--;
        }
    }

    /**
     * 1.48.0: the tile's 256 map blocks are made between a check and the write, not while holding the region's locks that
     * World Map's own threads (saving, texture building) wait for.
     */
    private Outcome commit(Object mp, LodTileExtractor.PreparedTile tile, boolean replaceCoarse) throws Throwable {
        Outcome outcome = this.commit(mp, tile, replaceCoarse, null);
        return outcome != null ? outcome : this.commit(mp, tile, replaceCoarse, this.makeBlocks(mp, tile));
    }

    /** With {@code blocks} null nothing is written, and null means the tile can be. */
    private Outcome commit(Object mp, LodTileExtractor.PreparedTile tile, boolean replaceCoarse, Object[] blocks) throws Throwable {
        var h = this.h;
        int tileChunkX = tile.chunkX() >> 2;
        int tileChunkZ = tile.chunkZ() >> 2;
        int localX = tileChunkX & 7;
        int localZ = tileChunkZ & 7;
        int insideX = tile.chunkX() & 3;
        int insideZ = tile.chunkZ() & 3;
        Object region = h.getLeafMapRegion.invoke(mp, MAIN_LAYER, tileChunkX >> 3, tileChunkZ >> 3, true);
        if (region == null) return Outcome.DEFERRED;

        synchronized (h.writerThreadPauseSync.invoke(region)) {
            if ((boolean) h.regionIsWritingPaused.invoke(region)) return Outcome.DEFERRED;
            Object tileChunk;
            boolean createdTileChunk = false;
            synchronized (region) {
                byte loadState = (byte) h.getLoadState.invoke(region);
                if (loadState != 2) {
                    if ((boolean) h.canRequestReload.invoke(region) || loadState == 3) return Outcome.AWAITING_LOAD;
                    return Outcome.LOAD_IN_FLIGHT;
                }
                h.registerVisit.invoke(region);
                if (!(boolean) h.isResting.invoke(region)) return Outcome.DEFERRED;
                tileChunk = h.regionGetChunk.invoke(region, localX, localZ);
                if (tileChunk != null) {
                    Object mapTile = h.getTile.invoke(tileChunk, insideX, insideZ);
                    if (!replaceCoarse && mapTile != null && (boolean) h.tileIsLoaded.invoke(mapTile) && (boolean) h.tileWasWrittenOnce.invoke(mapTile)) {
                        return Outcome.ALREADY_ON_MAP;
                    }
                }
                if (blocks == null) return null;
                h.setBeingWritten.invoke(region, true);
                if (tileChunk == null) {
                    tileChunk = h.newMapTileChunk.invoke(region, tileChunkX, tileChunkZ);
                    h.regionSetChunk.invoke(region, localX, localZ, tileChunk);
                    h.tileChunkSetLoadState.invoke(tileChunk, (byte) 2);
                    h.setAllCachePrepared.invoke(region, false);
                    createdTileChunk = true;
                }
            }
            if ((int) h.tileChunkGetLoadState.invoke(tileChunk) != 2) return Outcome.DEFERRED;
            if ((boolean) h.shouldDownloadFromPBO.invoke(h.getLeafTexture.invoke(tileChunk))) return Outcome.DEFERRED;
            this.writePixels(mp, region, tileChunk, createdTileChunk, localX, localZ, insideX, insideZ, tile, blocks);
            return Outcome.COMMITTED;
        }
    }

    private Object[] makeBlocks(Object mp, LodTileExtractor.PreparedTile tile) throws Throwable {
        var h = this.h;
        Object overlayManager = h.getOverlayManager.invoke(mp);
        var blocks = new Object[256];
        for (int i = 0; i < 256; i++) {
            Object block = h.newMapBlock.invoke();
            h.prepareForWriting.invoke(block, tile.worldBottomY());
            var runs = tile.overlays()[i];
            if (runs != null) {
                for (var run : runs) {
                    Object overlay = h.newOverlay.invoke(run.state(), run.light(), run.glowing());
                    h.increaseOpacity.invoke(overlay, run.opacity());
                    h.addOverlay.invoke(block, h.getOriginal.invoke(overlayManager, overlay));
                }
            }
            h.blockWrite.invoke(block, tile.floorState()[i], (int) tile.floorY()[i], (int) tile.topY()[i],
                    (ResourceKey<?>) tile.biome()[i], tile.light()[i], tile.glowing()[i], false);
            blocks[i] = block;
        }
        return blocks;
    }

    private void writePixels(Object mp, Object region, Object tileChunk, boolean createdTileChunk, int localX, int localZ,
                             int insideX, int insideZ, LodTileExtractor.PreparedTile tile, Object[] blocks) throws Throwable {
        var h = this.h;
        Object mapTile = h.getTile.invoke(tileChunk, insideX, insideZ);
        if (mapTile == null) {
            Object pool = h.getTilePool.invoke(mp);
            mapTile = h.poolGet.invoke(pool, (String) h.getCurrentDimension.invoke(mp), tile.chunkX(), tile.chunkZ());
            h.tileChunkSetChanged.invoke(tileChunk, true);
        }
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                h.setBlock.invoke(mapTile, x, z, blocks[x * 16 + z]);
            }
        }
        h.setWorldInterpretationVersion.invoke(mapTile, 1);
        h.setWrittenCave.invoke(mapTile, Integer.MAX_VALUE, (int) h.getCaveModeDepthConfig.invoke(mp));
        h.tileChunkSetChanged.invoke(tileChunk, true);
        h.setTile.invoke(tileChunk, insideX, insideZ, mapTile, h.getBlockStateShortShapeCache.invoke(mp), mp);
        h.setWrittenOnce.invoke(mapTile, true);
        h.setLoaded.invoke(mapTile, true);
        if (createdTileChunk) {
            if ((boolean) h.includeInSave.invoke(tileChunk)) {
                h.tileChunkSetHasHadTerrain.invoke(tileChunk);
            }
            h.highlightsPrepare.invoke(h.getMapRegionHighlightsPreparer.invoke(mp), region, localX, localZ, false);
        }

        var pending = this.rebuilds.get(tileChunk);
        if (pending == null) {
            pending = new PendingRebuild(region, tileChunk, localX, localZ, this.ticks);
            this.rebuilds.put(tileChunk, pending);
        }
        pending.lastTick = this.ticks;
        pending.touched |= 1 << (insideZ << 2 | insideX);
    }

    private boolean requestRegionLoad(Object mp, Object saveLoad, int regionX, int regionZ) throws Throwable {
        var h = this.h;
        Object region = h.getLeafMapRegion.invoke(mp, MAIN_LAYER, regionX, regionZ, true);
        if (region == null) return false;
        synchronized (region) {
            byte loadState = (byte) h.getLoadState.invoke(region);
            if (loadState == 2) return false;
            boolean revived = false;
            if (loadState == 3) {
                // Parked on its cached texture only; reload it with full data
                h.setLoadState.invoke(region, (byte) 4);
                revived = true;
            }
            if ((boolean) h.isResting.invoke(region) && (boolean) h.canRequestReload.invoke(region)) {
                h.setBeingWritten.invoke(region, true);
                h.requestLoad.invoke(saveLoad, region, REASON);
                return true;
            }
            if (revived) {
                h.setLoadState.invoke(region, (byte) 3);
            }
            return false;
        }
    }

    private void flushRebuilds(Object mp, Session s) throws Throwable {
        if (this.rebuilds.isEmpty()) return;
        var h = this.h;
        long start = System.nanoTime();
        Object tint = null, overlayManager = null, shapeCache = null, fastConfig = null;
        Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Iterator<PendingRebuild> it = this.rebuilds.values().iterator();
        while (it.hasNext()) {
            var pending = it.next();
            // Keep regions we still owe a texture rebuild from being unloaded
            if (visited.add(pending.region)) {
                synchronized (pending.region) {
                    if ((byte) h.getLoadState.invoke(pending.region) == 2) h.registerVisit.invoke(pending.region);
                }
            }
            boolean due = pending.touched == 0xFFFF || this.ticks - pending.lastTick >= REBUILD_IDLE_TICKS
                    || this.ticks - pending.firstTick >= REBUILD_MAX_DEFER_TICKS;
            if (!due || System.nanoTime() - start > REBUILD_BUDGET_NS) continue;
            synchronized (h.writerThreadPauseSync.invoke(pending.region)) {
                if ((boolean) h.regionIsWritingPaused.invoke(pending.region)) continue;
                synchronized (pending.region) {
                    if ((byte) h.getLoadState.invoke(pending.region) != 2
                            || h.regionGetChunk.invoke(pending.region, pending.localX, pending.localZ) != pending.tileChunk
                            || (int) h.tileChunkGetLoadState.invoke(pending.tileChunk) != 2) {
                        it.remove();//Unloaded meanwhile; World Map saved or dropped it
                        continue;
                    }
                    if (!(boolean) h.isResting.invoke(pending.region)) continue;
                    if ((boolean) h.tileChunkWasChanged.invoke(pending.tileChunk)) {
                        h.setBeingWritten.invoke(pending.region, true);
                        if (fastConfig == null) {
                            tint = h.getWorldBlockTintProvider.invoke(mp);
                            overlayManager = h.getOverlayManager.invoke(mp);
                            shapeCache = h.getBlockStateShortShapeCache.invoke(mp);
                            fastConfig = h.newMapUpdateFastConfig.invoke(mp);
                        }
                        h.tileChunkUpdateBuffers.invoke(pending.tileChunk, mp, tint, overlayManager, false, shapeCache, fastConfig);
                        h.tileChunkSetChanged.invoke(pending.tileChunk, false);
                    }
                    it.remove();
                }
            }
        }
    }

    /** Method handles into Xaero's World Map 1.44 internals. */
    static final class Handles {
        final MethodHandle getCurrentSession, sessionIsUsable, getMapProcessor;
        final MethodHandle renderThreadPauseSync, mainStuffSync, mainWorld, isWritingPaused, isWaitingForWorldUpdate,
                isCurrentMapLocked, isCurrentMultiworldWritable, getCurrentWorldId, getCurrentDimension, getCurrentMWId,
                getWorld, ignoreWorld, getMapWorld, getMapSaveLoad, getLeafMapRegion, getTilePool, getOverlayManager,
                getBlockStateShortShapeCache, getMapRegionHighlightsPreparer, getCaveModeDepthConfig,
                getWorldBlockTintProvider, newMapUpdateFastConfig;
        final MethodHandle isCacheOnlyMode, getCurrentDimensionId;
        final MethodHandle isRegionDetectionComplete, requestLoad;
        final MethodHandle writerThreadPauseSync, regionIsWritingPaused, getLoadState, setLoadState, isResting,
                registerVisit, setBeingWritten, canRequestReload, setAllCachePrepared, regionGetChunk, regionSetChunk;
        final MethodHandle newMapTileChunk, tileChunkGetLoadState, tileChunkSetLoadState, tileChunkSetChanged,
                tileChunkWasChanged, tileChunkUpdateBuffers, tileChunkSetHasHadTerrain, includeInSave, getLeafTexture,
                shouldDownloadFromPBO, getTile, setTile;
        final MethodHandle tileIsLoaded, tileWasWrittenOnce, poolGet, setBlock, setWorldInterpretationVersion,
                setWrittenCave, setWrittenOnce, setLoaded;
        final MethodHandle newMapBlock, prepareForWriting, blockWrite, addOverlay, newOverlay, increaseOpacity,
                getOriginal, highlightsPrepare;

        Handles() throws ReflectiveOperationException {
            var lookup = MethodHandles.lookup();
            Class<?> sessionClass = cls("xaero.map.WorldMapSession");
            Class<?> processor = cls("xaero.map.MapProcessor");
            Class<?> saveLoad = cls("xaero.map.file.MapSaveLoad");
            Class<?> mapWorld = cls("xaero.map.world.MapWorld");
            Class<?> region = cls("xaero.map.region.MapRegion");
            Class<?> tileChunk = cls("xaero.map.region.MapTileChunk");
            Class<?> tile = cls("xaero.map.region.MapTile");
            Class<?> block = cls("xaero.map.region.MapBlock");
            Class<?> overlay = cls("xaero.map.region.Overlay");
            Class<?> overlayManager = cls("xaero.map.region.OverlayManager");
            Class<?> pool = cls("xaero.map.pool.MapTilePool");
            Class<?> leafTexture = cls("xaero.map.region.texture.LeafRegionTexture");
            Class<?> shapeCache = cls("xaero.map.cache.BlockStateShortShapeCache");
            Class<?> highlights = cls("xaero.map.highlight.MapRegionHighlightsPreparer");
            Class<?> tint = cls("xaero.map.biome.BlockTintProvider");
            Class<?> fastConfig = cls("xaero.map.region.MapUpdateFastConfig");

            this.getCurrentSession = lookup.findStatic(sessionClass, "getCurrentSession", MethodType.methodType(sessionClass))
                    .asType(MethodType.methodType(Object.class));
            this.sessionIsUsable = virtual(lookup, sessionClass, "isUsable", boolean.class);
            this.getMapProcessor = virtual(lookup, sessionClass, "getMapProcessor", processor);
            this.renderThreadPauseSync = field(lookup, processor, "renderThreadPauseSync");
            this.mainStuffSync = field(lookup, processor, "mainStuffSync");
            this.mainWorld = field(lookup, processor, "mainWorld");
            this.isWritingPaused = virtual(lookup, processor, "isWritingPaused", boolean.class);
            this.isWaitingForWorldUpdate = virtual(lookup, processor, "isWaitingForWorldUpdate", boolean.class);
            this.isCurrentMapLocked = virtual(lookup, processor, "isCurrentMapLocked", boolean.class);
            this.isCurrentMultiworldWritable = virtual(lookup, processor, "isCurrentMultiworldWritable", boolean.class);
            this.getCurrentWorldId = virtual(lookup, processor, "getCurrentWorldId", String.class);
            this.getCurrentDimension = virtual(lookup, processor, "getCurrentDimension", String.class);
            this.getCurrentMWId = virtual(lookup, processor, "getCurrentMWId", String.class);
            this.getWorld = virtual(lookup, processor, "getWorld", ClientLevel.class);
            this.ignoreWorld = lookup.findVirtual(processor, "ignoreWorld", MethodType.methodType(boolean.class, net.minecraft.world.level.Level.class))
                    .asType(MethodType.methodType(boolean.class, Object.class, Object.class));
            this.getMapWorld = virtual(lookup, processor, "getMapWorld", mapWorld);
            this.getMapSaveLoad = virtual(lookup, processor, "getMapSaveLoad", saveLoad);
            this.getLeafMapRegion = lookup.findVirtual(processor, "getLeafMapRegion",
                            MethodType.methodType(region, int.class, int.class, int.class, boolean.class))
                    .asType(MethodType.methodType(Object.class, Object.class, int.class, int.class, int.class, boolean.class));
            this.getTilePool = virtual(lookup, processor, "getTilePool", pool);
            this.getOverlayManager = virtual(lookup, processor, "getOverlayManager", overlayManager);
            this.getBlockStateShortShapeCache = virtual(lookup, processor, "getBlockStateShortShapeCache", shapeCache);
            this.getMapRegionHighlightsPreparer = virtual(lookup, processor, "getMapRegionHighlightsPreparer", highlights);
            this.getCaveModeDepthConfig = virtual(lookup, processor, "getCaveModeDepthConfig", int.class);
            this.getWorldBlockTintProvider = virtual(lookup, processor, "getWorldBlockTintProvider", tint);
            this.newMapUpdateFastConfig = lookup.findConstructor(fastConfig, MethodType.methodType(void.class, processor))
                    .asType(MethodType.methodType(Object.class, Object.class));
            this.isCacheOnlyMode = virtual(lookup, mapWorld, "isCacheOnlyMode", boolean.class);
            this.getCurrentDimensionId = virtual(lookup, mapWorld, "getCurrentDimensionId", ResourceKey.class);
            this.isRegionDetectionComplete = virtual(lookup, saveLoad, "isRegionDetectionComplete", boolean.class);
            this.requestLoad = lookup.findVirtual(saveLoad, "requestLoad", MethodType.methodType(void.class, region, String.class))
                    .asType(MethodType.methodType(void.class, Object.class, Object.class, String.class));
            this.writerThreadPauseSync = field(lookup, region, "writerThreadPauseSync");
            this.regionIsWritingPaused = virtual(lookup, region, "isWritingPaused", boolean.class);
            this.getLoadState = virtual(lookup, region, "getLoadState", byte.class);
            this.setLoadState = setter(lookup, region, "setLoadState", byte.class);
            this.isResting = virtual(lookup, region, "isResting", boolean.class);
            this.registerVisit = virtual(lookup, region, "registerVisit", void.class);
            this.setBeingWritten = setter(lookup, region, "setBeingWritten", boolean.class);
            this.canRequestReload = virtual(lookup, region, "canRequestReload_unsynced", boolean.class);
            this.setAllCachePrepared = setter(lookup, region, "setAllCachePrepared", boolean.class);
            this.regionGetChunk = lookup.findVirtual(region, "getChunk", MethodType.methodType(tileChunk, int.class, int.class))
                    .asType(MethodType.methodType(Object.class, Object.class, int.class, int.class));
            this.regionSetChunk = lookup.findVirtual(region, "setChunk", MethodType.methodType(void.class, int.class, int.class, tileChunk))
                    .asType(MethodType.methodType(void.class, Object.class, int.class, int.class, Object.class));
            this.newMapTileChunk = lookup.findConstructor(tileChunk, MethodType.methodType(void.class, region, int.class, int.class))
                    .asType(MethodType.methodType(Object.class, Object.class, int.class, int.class));
            this.tileChunkGetLoadState = virtual(lookup, tileChunk, "getLoadState", int.class);
            this.tileChunkSetLoadState = setter(lookup, tileChunk, "setLoadState", byte.class);
            this.tileChunkSetChanged = setter(lookup, tileChunk, "setChanged", boolean.class);
            this.tileChunkWasChanged = virtual(lookup, tileChunk, "wasChanged", boolean.class);
            this.tileChunkUpdateBuffers = lookup.findVirtual(tileChunk, "updateBuffers",
                            MethodType.methodType(void.class, processor, tint, overlayManager, boolean.class, shapeCache, fastConfig))
                    .asType(MethodType.methodType(void.class, Object.class, Object.class, Object.class, Object.class, boolean.class, Object.class, Object.class));
            this.tileChunkSetHasHadTerrain = virtual(lookup, tileChunk, "setHasHadTerrain", void.class);
            this.includeInSave = virtual(lookup, tileChunk, "includeInSave", boolean.class);
            this.getLeafTexture = virtual(lookup, tileChunk, "getLeafTexture", leafTexture);
            this.shouldDownloadFromPBO = virtual(lookup, leafTexture, "shouldDownloadFromPBO", boolean.class);
            this.getTile = lookup.findVirtual(tileChunk, "getTile", MethodType.methodType(tile, int.class, int.class))
                    .asType(MethodType.methodType(Object.class, Object.class, int.class, int.class));
            this.setTile = lookup.findVirtual(tileChunk, "setTile", MethodType.methodType(void.class, int.class, int.class, tile, shapeCache, processor))
                    .asType(MethodType.methodType(void.class, Object.class, int.class, int.class, Object.class, Object.class, Object.class));
            this.tileIsLoaded = virtual(lookup, tile, "isLoaded", boolean.class);
            this.tileWasWrittenOnce = virtual(lookup, tile, "wasWrittenOnce", boolean.class);
            this.poolGet = lookup.findVirtual(pool, "get", MethodType.methodType(tile, String.class, int.class, int.class))
                    .asType(MethodType.methodType(Object.class, Object.class, String.class, int.class, int.class));
            this.setBlock = lookup.findVirtual(tile, "setBlock", MethodType.methodType(void.class, int.class, int.class, block))
                    .asType(MethodType.methodType(void.class, Object.class, int.class, int.class, Object.class));
            this.setWorldInterpretationVersion = setter(lookup, tile, "setWorldInterpretationVersion", int.class);
            this.setWrittenCave = lookup.findVirtual(tile, "setWrittenCave", MethodType.methodType(void.class, int.class, int.class))
                    .asType(MethodType.methodType(void.class, Object.class, int.class, int.class));
            this.setWrittenOnce = setter(lookup, tile, "setWrittenOnce", boolean.class);
            this.setLoaded = setter(lookup, tile, "setLoaded", boolean.class);
            this.newMapBlock = lookup.findConstructor(block, MethodType.methodType(void.class)).asType(MethodType.methodType(Object.class));
            this.prepareForWriting = setter(lookup, block, "prepareForWriting", int.class);
            this.blockWrite = lookup.findVirtual(block, "write", MethodType.methodType(void.class, BlockState.class, int.class, int.class,
                            ResourceKey.class, byte.class, boolean.class, boolean.class))
                    .asType(MethodType.methodType(void.class, Object.class, BlockState.class, int.class, int.class,
                            ResourceKey.class, byte.class, boolean.class, boolean.class));
            this.addOverlay = lookup.findVirtual(block, "addOverlay", MethodType.methodType(void.class, overlay))
                    .asType(MethodType.methodType(void.class, Object.class, Object.class));
            this.newOverlay = lookup.findConstructor(overlay, MethodType.methodType(void.class, BlockState.class, byte.class, boolean.class))
                    .asType(MethodType.methodType(Object.class, BlockState.class, byte.class, boolean.class));
            this.increaseOpacity = setter(lookup, overlay, "increaseOpacity", int.class);
            this.getOriginal = lookup.findVirtual(overlayManager, "getOriginal", MethodType.methodType(overlay, overlay))
                    .asType(MethodType.methodType(Object.class, Object.class, Object.class));
            this.highlightsPrepare = lookup.findVirtual(highlights, "prepare", MethodType.methodType(void.class, region, int.class, int.class, boolean.class))
                    .asType(MethodType.methodType(void.class, Object.class, Object.class, int.class, int.class, boolean.class));
            Logger.info("Xaero LOD map writer hooked into World Map");
        }

        private static Class<?> cls(String name) throws ClassNotFoundException {
            return Class.forName(name, false, XaeroLodMapWriter.class.getClassLoader());
        }

        /** No-arg instance method, erased to (Object) -> R (primitives kept, references become Object). */
        private static MethodHandle virtual(MethodHandles.Lookup lookup, Class<?> owner, String name, Class<?> ret) throws ReflectiveOperationException {
            return lookup.findVirtual(owner, name, MethodType.methodType(ret))
                    .asType(MethodType.methodType(ret.isPrimitive() ? ret : Object.class, Object.class));
        }

        /** One-argument void instance method, erased to (Object, arg) -> void. */
        private static MethodHandle setter(MethodHandles.Lookup lookup, Class<?> owner, String name, Class<?> arg) throws ReflectiveOperationException {
            return lookup.findVirtual(owner, name, MethodType.methodType(void.class, arg))
                    .asType(MethodType.methodType(void.class, Object.class, arg));
        }

        private static MethodHandle field(MethodHandles.Lookup lookup, Class<?> owner, String name) throws ReflectiveOperationException {
            return lookup.unreflectGetter(owner.getField(name)).asType(MethodType.methodType(Object.class, Object.class));
        }
    }
}
