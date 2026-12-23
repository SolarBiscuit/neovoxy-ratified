package me.cortex.voxy.commonImpl;

import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.config.section.SectionStorage;
import me.cortex.voxy.common.thread.ServiceManager;
import me.cortex.voxy.common.thread.UnifiedServiceThreadPool;
import me.cortex.voxy.common.util.MemoryBuffer;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.service.SectionSavingService;
import me.cortex.voxy.common.world.service.VoxelIngestService;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.locks.StampedLock;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

//TODO: add thread access verification (I.E. only accessible on a single thread)
public abstract class VoxyInstance {
    private volatile boolean isRunning = true;
    private final Thread worldCleaner;
    public final BooleanSupplier savingServiceRateLimiter;//Can run if this returns true
    protected final UnifiedServiceThreadPool threadPool;
    protected final SectionSavingService savingService;
    protected final VoxelIngestService ingestService;

    private static final long WORLD_SHUTDOWN_TIMEOUT_MILLIS = 10_000;

    private final StampedLock activeWorldLock = new StampedLock();
    private final HashMap<WorldIdentifier, WorldEngine> activeWorlds = new HashMap<>();

    protected final ImportManager importManager;

    public VoxyInstance() {
        if (!this.shouldCreateInstance()) {
            throw new DontCreateInstance();
        }
        Logger.info("Initializing voxy instance");
        this.threadPool = new UnifiedServiceThreadPool();
        this.savingService = new SectionSavingService(this.getServiceManager());
        this.ingestService = new VoxelIngestService(this.getServiceManager());
        this.importManager = this.createImportManager();
        this.savingServiceRateLimiter = ()->this.savingService.getTaskCount()<1200;
        this.worldCleaner = new Thread(()->{
            while (this.isRunning) {
                try {
                    //noinspection BusyWait
                    Thread.sleep(1000);
                } catch (InterruptedException e) {
                    return;//We are exiting, so just exit
                }
                try {
                    this.cleanIdle();
                } catch (Throwable e) {
                    //Keep cleaning: a dead cleaner never frees idle worlds (DB handles, section LRU) again this session
                    Logger.error("Exception in world cleaner",e);
                }
            }
        });
        this.worldCleaner.setPriority(Thread.MIN_PRIORITY);
        this.worldCleaner.setName("Active world cleaner");
        this.worldCleaner.setDaemon(true);
        this.worldCleaner.start();
    }

    protected boolean shouldCreateInstance() {
        return true;
    }

    protected void setNumThreads(int threads) {
        if (threads<0) throw new IllegalArgumentException("Num threads <0");
        if (this.threadPool.setNumThreads(threads)) {
            Logger.info("Dedicated voxy thread pool size: " + threads);
        }
    }

    public void updateDedicatedThreads() {
        this.setNumThreads(3);
    }

    protected ImportManager createImportManager() {
        return new ImportManager();
    }

    public ServiceManager getServiceManager() {
        return this.threadPool.serviceManager;
    }
    public UnifiedServiceThreadPool getThreadPool() {
        return this.threadPool;
    }
    public VoxelIngestService getIngestService() {
        return this.ingestService;
    }
    public ImportManager getImportManager() {
        return this.importManager;
    }

    //TODO: reference count the world object
    // have automatic world cleanup after ~1 minute of inactivity and the reference count equaling zero possibly
    // note, the reference count should be separate from the number of active chunks to prevent many issues
    // a world is no longer active once it has no reference counts and no active chunks associated with it
    public WorldEngine getNullable(WorldIdentifier identifier) {
        if (!this.isRunning) return null;
        var cache = identifier.cachedEngineObject;
        WorldEngine world;
        if (cache == null) {
            world = null;
        } else {
            world = cache.get();
            if (world == null) {
                identifier.cachedEngineObject = null;
            } else {
                if (world.isLive()) {
                    if (world.instanceIn != this) {
                        throw new IllegalStateException("World cannot be in identifier cache, alive and not part of this instance");
                    }
                    //Successful cache hit
                } else {
                    identifier.cachedEngineObject = null;
                    world = null;
                }
            }
        }
        if (world == null) {//If the cached world is null, try get from the active worlds
            long stamp = this.activeWorldLock.readLock();
            try {
                world = this.activeWorlds.get(identifier);
            } finally {
                this.activeWorldLock.unlockRead(stamp);
            }
            if (world != null) {//Setup cache
                identifier.cachedEngineObject = new WeakReference<>(world);
            }
        }
        if (world != null) {
            //Mark the world as active
            world.markActive();
        }
        return world;
    }

    public WorldEngine getOrCreate(WorldIdentifier identifier) {
        return this.getOrCreate(identifier, false);
    }

    public WorldEngine getOrCreate(WorldIdentifier identifier, boolean incrementRef) {
        if (!this.isRunning) {
            Logger.error("Tried getting world object on voxy instance but its not running");
            return null;
        }
        var world = this.getNullable(identifier);
        if (world != null) {
            world.markActive();
            //If the world got idle-freed concurrently, fall through to the locked path which recreates it
            if (incrementRef ? world.tryAcquireRef() : world.isLive()) {
                return world;
            }
        }
        long stamp = this.activeWorldLock.writeLock();
        try {
            if (!this.isRunning) {
                Logger.error("Tried getting world object on voxy instance but its not running");
                return null;
            }

            world = this.activeWorlds.get(identifier);
            if (world == null) {
                //Create world here (opening its storage can throw, e.g. the LOD database is held by another instance;
                // the lock must still be released or every later lookup, including the render thread's, blocks forever)
                world = this.createWorld(identifier);
            }
            world.markActive();

            if (incrementRef) world.acquireRef();
        } finally {
            this.activeWorldLock.unlockWrite(stamp);
        }
        identifier.cachedEngineObject = new WeakReference<>(world);
        return world;
    }


    protected abstract SectionStorage createStorage(WorldIdentifier identifier);

    /** 1.47.4 (M1): idle sections each new world engine keeps; read when an engine opens. */
    protected int sectionCacheSize() {
        return WorldEngine.defaultSectionCacheSize();
    }

    private WorldEngine createWorld(WorldIdentifier identifier) {
        if (!this.isRunning) {
            throw new IllegalStateException("Cannot create world while not running");
        }
        if (this.activeWorlds.containsKey(identifier)) {
            throw new IllegalStateException("Existing world with identifier");
        }
        Logger.info("Creating new world engine: " + identifier.getLongHash() + "@" + System.identityHashCode(this));
        int cacheSize = this.sectionCacheSize();
        var world = new WorldEngine(this.createStorage(identifier), this, cacheSize);
        world.setSaveCallback(this.savingService::enqueueSave);
        this.activeWorlds.put(identifier, world);
        //1.47.4 (M1): each engine has its own idle cache, so the worst case is this many times the limit
        Logger.info("Idle section cache: " + cacheSize + " sections (" + (cacheSize * WorldEngine.SECTION_BYTES >> 20)
                + " MB) per world engine; " + this.activeWorlds.size() + " engine(s) open");
        return world;
    }

    public void cleanIdle() {
        List<WorldIdentifier> idleWorlds = null;
        {
            //1.47.4: unlock in finally; a throw here (isWorldIdle) left the read lock held, and every later writeLock (world
            // creation, idle cleanup) waited for it forever
            long stamp = this.activeWorldLock.readLock();
            try {
                for (var pair : this.activeWorlds.entrySet()) {
                    if (pair.getValue().isWorldIdle()) {
                        if (idleWorlds == null) idleWorlds = new ArrayList<>();
                        idleWorlds.add(pair.getKey());
                    }
                }
            } finally {
                this.activeWorldLock.unlockRead(stamp);
            }
        }

        if (idleWorlds != null) {
            //Shutdown and clear all idle worlds
            long stamp = this.activeWorldLock.writeLock();
            try {
                for (var id : idleWorlds) {
                    var world = this.activeWorlds.get(id);
                    if (world == null) continue;//Race condition between unlock read and acquire write
                    //The idle check and free is atomic with respect to acquireRef (the lock free getNullable cache path can
                    // hand out the world without this lock), so a world is never freed while someone is taking a ref to it
                    if (!world.tryFreeIfIdle()) continue;//No longer idle
                    this.activeWorlds.remove(id);
                    Logger.info("Shut down idle world: " + id.getLongHash());
                }
            } finally {
                this.activeWorldLock.unlockWrite(stamp);
            }
        }
    }

    public void addDebug(List<String> debug) {
        debug.add("MemoryBuffer, Count/Size (mb): " + MemoryBuffer.getCount() + "/" + (MemoryBuffer.getTotalSize()/1_000_000));
        String worldSectionCounts;
        long stamp = this.activeWorldLock.readLock();
        try {
            worldSectionCounts = this.activeWorlds.values().stream().map(a->""+a.getActiveSectionCount()).collect(Collectors.joining(", "));
        } finally {
            this.activeWorldLock.unlockRead(stamp);
        }
        debug.add("I/S/AWSC: " + this.ingestService.getTaskCount() + "/" + this.savingService.getTaskCount() + "/[" + worldSectionCounts + "]");//Active world section count
    }

    public void shutdown() {
        Logger.info("Shutting down voxy instance");
        this.isRunning = false;
        //The cleaner sleeps for 1s between passes, interrupt it so we dont wait for it (its InterruptedException path exits)
        this.worldCleaner.interrupt();
        try {
            this.worldCleaner.join();
        } catch (InterruptedException e) {
            throw new RuntimeException(e);
        }
        this.cleanIdle();

        if (!this.activeWorlds.isEmpty()) {
            List<WorldEngine> worlds;
            long stamp = this.activeWorldLock.readLock();
            try {
                worlds = new ArrayList<>(this.activeWorlds.values());
            } finally {
                this.activeWorldLock.unlockRead(stamp);
            }
            //Outside the lock and one by one: a failing cancel must neither leak the lock nor skip saving and closing
            for (var world : worlds) {
                try {
                    this.importManager.cancelImport(world);
                } catch (Throwable e) {
                    Logger.error("Failed to cancel import on shutdown", e);
                }
            }
        }

        try {this.ingestService.shutdown();} catch (Throwable e) {Logger.error(e);}
        try {this.savingService.shutdown();} catch (Throwable e) {Logger.error(e);}


        long stamp = this.activeWorldLock.writeLock();
        try {

        if (!this.activeWorlds.isEmpty()) {
            boolean printedNotice = false;
            for (var world : new ArrayList<>(this.activeWorlds.values())) {
                if (world.isWorldUsed()) {
                    if (!printedNotice) {
                        printedNotice = true;
                        Logger.error("Not all worlds shutdown, force closing worlds");
                    }
                    //Dont lock in the loopy thing, this should basicly never happen if it does something horrific happened
                    this.activeWorldLock.unlockWrite(stamp);
                    long deadline = System.currentTimeMillis() + WORLD_SHUTDOWN_TIMEOUT_MILLIS;
                    boolean timedOut = false;
                    while (world.isWorldUsed()) {
                        if (deadline < System.currentTimeMillis()) {
                            timedOut = true;
                            break;
                        }
                        try {
                            //noinspection BusyWait
                            Thread.sleep(10);
                        } catch (InterruptedException e) {
                            throw new RuntimeException(e);
                        }
                    }
                    stamp = this.activeWorldLock.writeLock();
                    if (timedOut) {
                        //Something leaked a ref/section, dont hang the game forever, force free it (unsaved changes in held sections are lost)
                        Logger.error("Timed out waiting for world to stop being used, refs held: " + world.getRefCount() + ", loaded sections: " + world.getActiveSectionCount() + ", force freeing");
                    }
                }
                //Free the world
                try {
                    world.free(true);
                } catch (Exception e) {
                    Logger.error("Failed to free world on shutdown", e);
                }
            }
            this.activeWorlds.clear();
        }

        try {this.threadPool.shutdown();} catch (Throwable e) {Logger.error(e);}

        if (!this.activeWorlds.isEmpty()) {
            Logger.error("Not all worlds shutdown", new IllegalStateException());
            this.activeWorlds.clear();
        }
        me.cortex.voxy.common.world.WorldSection.clearArrayCache();
        Logger.info("Instance shutdown");
        } finally {
            this.activeWorldLock.unlockWrite(stamp);
        }
    }

    public boolean isIngestEnabled(WorldIdentifier worldId) {
        return true;
    }

    public boolean isRunning() {
        return this.isRunning;
    }
}