package me.cortex.voxy.client.compat.xaero;

import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.common.Logger;
import net.minecraft.Util;
import net.minecraft.client.Minecraft;
import net.minecraft.world.level.ChunkPos;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.ModList;

import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Pattern;

/**
 * Keeps Xaero's World Map (and the minimap, which draws from it) in step with chunks that exist in the world save
 * but were never seen by the client: distant LOD generation, Chunky and similar, or regions whose map cache predates
 * their chunks.
 * <p>
 * In singleplayer World Map builds each 32x32-chunk region straight from the world's region file and keeps a texture
 * cache ({@code <x>_<z>.xwmc}). It only re-reads the region file when that cache is missing or outdated and only knows
 * about region files that existed when the world was opened. This periodically compares every region file with its
 * cache; for regions whose file is newer (or that World Map has not detected) it registers the region, marks the cache
 * outdated through World Map's own {@code convertCacheToOutdated} and asks World Map's loader to rebuild it, one region
 * at a time, the same way World Map's "full reload" does. Multiplayer and multiworld maps are left alone.
 * <p>
 * World Map is an optional dependency and is accessed by reflection; if its internals change this disables itself.
 */
public final class XaeroWorldMapSync {
    public static final XaeroWorldMapSync INSTANCE = new XaeroWorldMapSync();

    private static final long SCAN_INTERVAL_MS = 30_000;
    private static final long RETRY_DELAY_MS = 5_000;
    private static final int MAX_ATTEMPTS = 4;
    // World Map treats region files this small as empty (MapSaveLoad.loadRegion)
    private static final long EMPTY_REGION_FILE_SIZE = 8192;
    private static final int MAIN_LAYER = Integer.MAX_VALUE;
    private static final String REASON = "voxy map sync";
    private static final Pattern REGION_FILE = Pattern.compile("^r\\.(-?\\d+)\\.(-?\\d+)\\.mca$");

    private XaeroApi api;
    private boolean disabled;

    private static final class Pending {
        final int x, z;
        final File regionFile;
        long targetTime;
        int attempts;
        long nextTry;

        Pending(int x, int z, File regionFile, long targetTime) {
            this.x = x;
            this.z = z;
            this.regionFile = regionFile;
            this.targetTime = targetTime;
        }
    }

    private record Candidate(int x, int z, File regionFile, long modified) {
    }

    private final Long2ObjectOpenHashMap<Pending> pending = new Long2ObjectOpenHashMap<>();
    // Region file time each region was last synced to, so one change is only rebuilt once per session
    private final Long2LongOpenHashMap synced = new Long2LongOpenHashMap();
    private CompletableFuture<List<Candidate>> scan;
    private long lastScan;
    private String mapKey;
    private volatile int queued;

    private XaeroWorldMapSync() {
        this.synced.defaultReturnValue(Long.MIN_VALUE);
    }

    /** Regions waiting to be rebuilt, for the generation HUD. */
    public int queuedRegions() {
        return this.queued;
    }

    public static boolean isWorldMapLoaded() {
        return ModList.get() != null && ModList.get().isLoaded("xaeroworldmap");
    }

    @SubscribeEvent
    public void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END || this.disabled) return;
        try {
            this.tick();
        } catch (Throwable t) {
            this.disabled = true;
            this.reset(null);
            Logger.error("Xaero's World Map sync failed and is disabled until restart", t);
        }
    }

    private void reset(String key) {
        this.mapKey = key;
        this.pending.clear();
        this.synced.clear();
        this.scan = null;
        this.lastScan = 0;
        this.queued = 0;
    }

    private void tick() throws Exception {
        var minecraft = Minecraft.getInstance();
        if (!VoxyConfig.CONFIG.xaeroMapSync || minecraft.level == null || minecraft.getSingleplayerServer() == null
                || !isWorldMapLoaded()) {
            if (this.mapKey != null) this.reset(null);
            return;
        }
        if (this.api == null) {
            this.api = new XaeroApi();
        }
        var api = this.api;

        Object session = api.getCurrentSession.invoke(null);
        if (session == null) return;
        Object processor = api.getMapProcessor.invoke(session);
        if (processor == null) return;

        synchronized (api.renderThreadPauseSync.get(processor)) {
            Object saveLoad = api.getMapSaveLoad.invoke(processor);
            Object mapWorld = api.getMapWorld.invoke(processor);
            if (saveLoad == null || mapWorld == null) return;
            if (!(boolean) api.isRegionDetectionComplete.invoke(saveLoad)
                    || (boolean) api.isWaitingForWorldUpdate.invoke(processor)
                    || (boolean) api.isCurrentMapLocked.invoke(processor)) return;
            Object dimension = api.getCurrentDimension.invoke(mapWorld);
            if (dimension == null || api.getCurrentDimensionId.invoke(mapWorld) != minecraft.level.dimension()) return;
            // Only World Map's singleplayer world-save map is built from region files
            if (!(boolean) api.isUsingWorldSave.invoke(dimension)) return;
            Object dataHandler = api.getWorldDataHandler.invoke(processor);
            Path worldDir = dataHandler == null ? null : (Path) api.getWorldDir.invoke(dataHandler);
            String worldId = (String) api.getCurrentWorldId.invoke(processor);
            if (worldDir == null || worldId == null) return;
            String dimId = (String) api.getCurrentDimId.invoke(processor);
            String mwId = (String) api.getCurrentMWId.invoke(processor);
            int globalVersion = (int) api.getGlobalVersion.invoke(processor);

            String key = worldId + '|' + dimId + '|' + mwId + '|' + globalVersion;
            if (!key.equals(this.mapKey)) {
                this.reset(key);
            }
            // Cache folder of the main (non-cave) layer, as MapSaveLoad.getCacheFile builds it
            Path cacheFolder = ((Path) api.getMWSubFolder.invoke(saveLoad, worldId, dimId, mwId)).resolve("cache_" + globalVersion);

            this.pollScan(worldDir.resolve("region"), cacheFolder);
            this.processOne(api, processor, saveLoad, dimension, cacheFolder, worldId, dimId, mwId, globalVersion);
            this.queued = this.pending.size();
        }
    }

    private void pollScan(Path regionDir, Path cacheFolder) {
        long now = System.currentTimeMillis();
        if (this.scan == null) {
            if (now - this.lastScan < SCAN_INTERVAL_MS) return;
            this.lastScan = now;
            this.scan = CompletableFuture.supplyAsync(() -> scanRegions(regionDir, cacheFolder), Util.backgroundExecutor());
            return;
        }
        if (!this.scan.isDone()) return;
        List<Candidate> candidates;
        try {
            candidates = this.scan.join();
        } catch (Exception e) {
            Logger.error("Xaero's World Map sync could not scan " + regionDir, e);
            candidates = List.of();
        }
        this.scan = null;
        for (var candidate : candidates) {
            long key = ChunkPos.asLong(candidate.x, candidate.z);
            if (this.synced.get(key) >= candidate.modified) continue;
            var existing = this.pending.get(key);
            if (existing == null) {
                this.pending.put(key, new Pending(candidate.x, candidate.z, candidate.regionFile, candidate.modified));
            } else if (existing.targetTime < candidate.modified) {
                existing.targetTime = candidate.modified;
                existing.attempts = 0;
            }
        }
    }

    /** Region files that are newer than their World Map cache, or have none. Runs off-thread. */
    private static List<Candidate> scanRegions(Path regionDir, Path cacheFolder) {
        List<Candidate> out = new ArrayList<>();
        File[] files = regionDir.toFile().listFiles();
        if (files == null) return out;
        for (File file : files) {
            var matcher = REGION_FILE.matcher(file.getName());
            if (!matcher.matches() || file.length() <= EMPTY_REGION_FILE_SIZE) continue;
            int x, z;
            try {
                x = Integer.parseInt(matcher.group(1));
                z = Integer.parseInt(matcher.group(2));
            } catch (NumberFormatException e) {
                continue;
            }
            long modified = file.lastModified();
            File cache = cacheFolder.resolve(x + "_" + z + ".xwmc").toFile();
            if (!cache.exists() || cache.lastModified() < modified) {
                out.add(new Candidate(x, z, file, modified));
            }
        }
        return out;
    }

    private void processOne(XaeroApi api, Object processor, Object saveLoad, Object dimension, Path cacheFolder,
                            String worldId, String dimId, String mwId, int globalVersion) throws Exception {
        if (this.pending.isEmpty()) return;
        // One region at a time, gated like World Map's own full reload
        Object nextToLoad = api.getNextToLoadByViewing.invoke(saveLoad);
        if (nextToLoad != null && !(boolean) api.shouldAllowAnotherRegionToLoad.invoke(nextToLoad)) return;

        long now = System.currentTimeMillis();
        var player = Minecraft.getInstance().player;
        int playerRegionX = player == null ? 0 : player.chunkPosition().x >> 5;
        int playerRegionZ = player == null ? 0 : player.chunkPosition().z >> 5;
        Pending next = null;
        long bestDistance = Long.MAX_VALUE;
        for (var entry : this.pending.values()) {
            if (entry.nextTry > now) continue;
            long dx = entry.x - playerRegionX, dz = entry.z - playerRegionZ;
            long distance = dx * dx + dz * dz;
            if (distance < bestDistance) {
                bestDistance = distance;
                next = entry;
            }
        }
        if (next == null) return;
        long key = ChunkPos.asLong(next.x, next.z);

        File cache = cacheFolder.resolve(next.x + "_" + next.z + ".xwmc").toFile();
        if ((cache.exists() && cache.lastModified() >= next.targetTime) || next.attempts >= MAX_ATTEMPTS) {
            // Rebuilt and recached, or World Map keeps declining it (e.g. no finished chunks yet)
            this.synced.put(key, next.targetTime);
            this.pending.remove(key);
            return;
        }

        if (api.getWorldSaveRegionDetection.invoke(dimension, next.x, next.z) == null) {
            // Region file created after World Map scanned the world
            api.addWorldSaveRegionDetection.invoke(dimension,
                    api.newRegionDetection.newInstance(worldId, dimId, mwId, next.x, next.z, next.regionFile, globalVersion, true));
        }

        Object region = api.getLeafMapRegion.invoke(processor, MAIN_LAYER, next.x, next.z, false);
        if (region == null) {
            // Not in memory: outdate the cache on disk so the region is read from the world save when created
            if (cache.exists()) {
                api.convertToOutdated.invoke(null, cache.toPath(), 5);
            }
            region = api.getLeafMapRegion.invoke(processor, MAIN_LAYER, next.x, next.z, true);
            if (region == null) {
                next.nextTry = now + RETRY_DELAY_MS;
                return;
            }
        }
        api.setHasHadTerrain.invoke(region);

        synchronized (region) {
            byte loadState = (byte) api.getLoadState.invoke(region);
            // Busy, or loaded around the player where World Map's writer keeps it live: try again later
            if (!(boolean) api.canRequestReload.invoke(region) || loadState == 2) {
                next.nextTry = now + RETRY_DELAY_MS;
                return;
            }
            if (api.getCacheFile.invoke(region) != null) {
                api.convertCacheToOutdated.invoke(region, saveLoad, REASON);
            } else {
                api.setShouldCache.invoke(region, true, REASON);
            }
            api.requestLoad.invoke(saveLoad, region, REASON, true);
            api.setNextToLoadByViewing.invoke(saveLoad, region);
        }
        next.attempts++;
        next.nextTry = now + RETRY_DELAY_MS;
    }

    /** Reflection handles into Xaero's World Map 1.44 internals. */
    private static final class XaeroApi {
        final Method getCurrentSession, getMapProcessor;
        final Field renderThreadPauseSync;
        final Method getMapSaveLoad, getMapWorld, getWorldDataHandler, getCurrentWorldId, getCurrentDimId, getCurrentMWId,
                getGlobalVersion, isWaitingForWorldUpdate, isCurrentMapLocked, getLeafMapRegion;
        final Method getCurrentDimension, getCurrentDimensionId;
        final Method isUsingWorldSave, getWorldSaveRegionDetection, addWorldSaveRegionDetection;
        final Constructor<?> newRegionDetection;
        final Method isRegionDetectionComplete, getMWSubFolder, requestLoad, getNextToLoadByViewing, setNextToLoadByViewing;
        final Method shouldAllowAnotherRegionToLoad, getCacheFile, setShouldCache;
        final Method getLoadState, setHasHadTerrain, canRequestReload, convertCacheToOutdated;
        final Method getWorldDir, convertToOutdated;

        XaeroApi() throws ReflectiveOperationException {
            Class<?> session = cls("xaero.map.WorldMapSession");
            Class<?> processor = cls("xaero.map.MapProcessor");
            Class<?> mapWorld = cls("xaero.map.world.MapWorld");
            Class<?> dimension = cls("xaero.map.world.MapDimension");
            Class<?> detection = cls("xaero.map.file.RegionDetection");
            Class<?> saveLoad = cls("xaero.map.file.MapSaveLoad");
            Class<?> leveledRegion = cls("xaero.map.region.LeveledRegion");
            Class<?> region = cls("xaero.map.region.MapRegion");
            Class<?> dataHandler = cls("xaero.map.file.worldsave.WorldDataHandler");
            Class<?> misc = cls("xaero.map.misc.Misc");

            this.getCurrentSession = session.getMethod("getCurrentSession");
            this.getMapProcessor = session.getMethod("getMapProcessor");
            this.renderThreadPauseSync = processor.getField("renderThreadPauseSync");
            this.getMapSaveLoad = processor.getMethod("getMapSaveLoad");
            this.getMapWorld = processor.getMethod("getMapWorld");
            this.getWorldDataHandler = processor.getMethod("getWorldDataHandler");
            this.getCurrentWorldId = processor.getMethod("getCurrentWorldId");
            this.getCurrentDimId = processor.getMethod("getCurrentDimId");
            this.getCurrentMWId = processor.getMethod("getCurrentMWId");
            this.getGlobalVersion = processor.getMethod("getGlobalVersion");
            this.isWaitingForWorldUpdate = processor.getMethod("isWaitingForWorldUpdate");
            this.isCurrentMapLocked = processor.getMethod("isCurrentMapLocked");
            this.getLeafMapRegion = processor.getMethod("getLeafMapRegion", int.class, int.class, int.class, boolean.class);
            this.getCurrentDimension = mapWorld.getMethod("getCurrentDimension");
            this.getCurrentDimensionId = mapWorld.getMethod("getCurrentDimensionId");
            this.isUsingWorldSave = dimension.getMethod("isUsingWorldSave");
            this.getWorldSaveRegionDetection = dimension.getMethod("getWorldSaveRegionDetection", int.class, int.class);
            this.addWorldSaveRegionDetection = dimension.getMethod("addWorldSaveRegionDetection", detection);
            this.newRegionDetection = detection.getConstructor(String.class, String.class, String.class,
                    int.class, int.class, File.class, int.class, boolean.class);
            this.isRegionDetectionComplete = saveLoad.getMethod("isRegionDetectionComplete");
            this.getMWSubFolder = saveLoad.getMethod("getMWSubFolder", String.class, String.class, String.class);
            this.requestLoad = saveLoad.getMethod("requestLoad", region, String.class, boolean.class);
            this.getNextToLoadByViewing = saveLoad.getMethod("getNextToLoadByViewing");
            this.setNextToLoadByViewing = saveLoad.getMethod("setNextToLoadByViewing", leveledRegion);
            this.shouldAllowAnotherRegionToLoad = leveledRegion.getMethod("shouldAllowAnotherRegionToLoad");
            this.getCacheFile = leveledRegion.getMethod("getCacheFile");
            this.setShouldCache = leveledRegion.getMethod("setShouldCache", boolean.class, String.class);
            this.getLoadState = region.getMethod("getLoadState");
            this.setHasHadTerrain = region.getMethod("setHasHadTerrain");
            this.canRequestReload = region.getMethod("canRequestReload_unsynced");
            this.convertCacheToOutdated = region.getMethod("convertCacheToOutdated", saveLoad, String.class);
            this.getWorldDir = dataHandler.getMethod("getWorldDir");
            this.convertToOutdated = misc.getMethod("convertToOutdated", Path.class, int.class);
            Logger.info("Xaero's World Map sync hooked into World Map");
        }

        private static Class<?> cls(String name) throws ClassNotFoundException {
            return Class.forName(name, false, XaeroWorldMapSync.class.getClassLoader());
        }
    }
}
