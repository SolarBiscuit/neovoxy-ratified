package me.cortex.voxy.common.world;

import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.config.section.SectionStorage;
import me.cortex.voxy.common.util.TrackedObject;
import me.cortex.voxy.common.world.other.Mapper;
import me.cortex.voxy.commonImpl.VoxyInstance;
import org.jetbrains.annotations.Nullable;

import java.lang.invoke.VarHandle;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/** Client LOD world. VSS streams columns into this type; keep package and ingest methods stable. */
public final class WorldEngine {
    public static final int MAX_LOD_LAYER = 4;

    public static final int UPDATE_TYPE_BLOCK_BIT = 1;
    public static final int UPDATE_TYPE_CHILD_EXISTENCE_BIT = 2;
    public static final int UPDATE_TYPE_DONT_SAVE = 4;
    public static final int DEFAULT_UPDATE_FLAGS = UPDATE_TYPE_BLOCK_BIT | UPDATE_TYPE_CHILD_EXISTENCE_BIT;

    public interface ISectionChangeCallback {void accept(WorldSection section, int updateFlags, int neighborMsk);}
    public interface ISectionSaveCallback {boolean save(WorldEngine engine, WorldSection section, boolean nonBlocking, boolean sectionAlreadyAcquired);}

    private final TrackedObject thisTracker = TrackedObject.createTrackedObject(this);

    public final SectionStorage storage;
    private final Mapper mapper;
    private final ActiveSectionTracker sectionTracker;
    //Volatile as these are swapped (e.g. set to null on render system shutdown) from other threads, always read into a local
    private volatile ISectionChangeCallback dirtyCallback;
    private volatile ISectionSaveCallback saveCallback;
    volatile boolean isLive = true;

    public void setDirtyCallback(ISectionChangeCallback callback) {
        this.dirtyCallback = callback;
    }

    public void setSaveCallback(ISectionSaveCallback callback) {
        this.saveCallback = callback;
    }

    public Mapper getMapper() {return this.mapper;}
    public boolean isLive() {return this.isLive;}

    public final @Nullable VoxyInstance instanceIn;
    private final AtomicInteger refCount = new AtomicInteger();
    //WorldUpdater.seedFreshSections: one seeding at a time per top level section, so two ingest workers never split the
    // seeding of a shared fresh coarse section between them (one took its fresh flag, the other copied it while still air).
    // 1.47.0: striped. A path stays inside its top level section, so paths under different ones share nothing, and one
    // lock made every ingest worker wait for one worker's storage reads in new terrain
    private final Object[] seedLocks = new Object[64];
    {
        for (int i = 0; i < this.seedLocks.length; i++) {
            this.seedLocks[i] = new Object();
        }
    }

    /** x, y, z: position of the {@link #MAX_LOD_LAYER} section. */
    Object seedLock(int x, int y, int z) {
        int hash = (x * 31 + z) * 31 + y;
        hash ^= hash >>> 16;
        return this.seedLocks[(hash ^ (hash >>> 6)) & (this.seedLocks.length - 1)];
    }
    //Ref count value while the world is being checked/freed by the idle cleaner, acquireRef cannot succeed while in this state
    private static final int FREEING_REF_COUNT = Integer.MIN_VALUE;
    //Terminal: the world was freed, no ref can ever be taken again
    private static final int FREED_REF_COUNT = Integer.MIN_VALUE + 1;
    private volatile boolean loggedDeadRelease;
    private final int sectionCacheSize;
    volatile long lastActiveTime = System.currentTimeMillis();//Time in millis the world was last "active" i.e. had a total ref count or active section count of != 0

    public WorldEngine(SectionStorage storage) {
        this(storage, null);
    }

    public WorldEngine(SectionStorage storage, @Nullable VoxyInstance instance) {
        this(storage, instance, defaultSectionCacheSize());
    }

    /** Bytes of heap one cached {@link WorldSection} holds: its {@code long[32*32*32]}. */
    public static final long SECTION_BYTES = 32L * 32L * 32L * Long.BYTES;

    /**
     * 1.47.4 (M1): idle sections kept per engine, sized from the max heap: a 64th of it, 256-2048 sections (64 MB at a
     * 4 GB heap, 128 MB at 8 GB, 256 MB at 16 GB, 512 MB from 32 GB). Upstream kept a flat 2048 (512 MB) from about 4 GB,
     * the largest single heap holder in RatPack 2.9 on its 8 GB heap.
     */
    public static int defaultSectionCacheSize() {
        return sectionCacheSizeForHeap(Runtime.getRuntime().maxMemory());
    }

    public static int sectionCacheSizeForHeap(long maxHeapBytes) {
        long sections = maxHeapBytes / 64L / SECTION_BYTES;
        return (int) Math.max(256L, Math.min(2048L, sections));
    }

    /** 1.47.4 (M1): the {@code section_cache_mb} setting: 0 = {@link #defaultSectionCacheSize}, else 4 sections a MB, 64-8192. */
    public static int sectionCacheSizeForMb(int mb) {
        if (mb <= 0) return defaultSectionCacheSize();
        return (int) Math.max(64L, Math.min(8192L, mb * 4L));
    }

    /** @param cacheSize idle sections kept after their last reference goes (the size of the tracker's LRU cache) */
    public WorldEngine(SectionStorage storage, @Nullable VoxyInstance instance, int cacheSize) {
        this.instanceIn = instance;
        this.sectionCacheSize = cacheSize;

        this.storage = storage;
        try {
            this.mapper = new Mapper(this.storage);
        } catch (Throwable t) {
            //Do not keep the opened storage (and its file lock) or the tracker alive: every retry would fail to reopen it
            try {
                storage.close();
            } catch (Throwable closeFailure) {
                t.addSuppressed(closeFailure);
            }
            this.thisTracker.free();
            throw t;
        }
        //5 cache size bits means that the section tracker has 32 separate maps that it uses
        this.sectionTracker = new ActiveSectionTracker(6, storage::loadSection, cacheSize, this);
    }

    public WorldSection acquireIfExists(int lvl, int x, int y, int z) {
        if (!this.isLive) throw new IllegalStateException("World is not live");
        return this.sectionTracker.acquire(lvl, x, y, z, true);
    }

    public WorldSection acquire(int lvl, int x, int y, int z) {
        if (!this.isLive) throw new IllegalStateException("World is not live");
        return this.sectionTracker.acquire(lvl, x, y, z, false);
    }

    public WorldSection acquire(long pos) {
        if (!this.isLive) throw new IllegalStateException("World is not live");
        return this.sectionTracker.acquire(pos, false);
    }

    public WorldSection acquireIfExists(long pos) {
        if (!this.isLive) throw new IllegalStateException("World is not live");
        return this.sectionTracker.acquire(pos, true);
    }

    public static final int POS_FORMAT_VERSION = 1;

    //TODO: Fixme/optimize, cause as the lvl gets higher, the size of x,y,z gets smaller so i can dynamically compact the format
    // depending on the lvl, which should optimize colisions and whatnot
    public static long getWorldSectionId(int lvl, int x, int y, int z) {
        return ((long)lvl<<60)|((long)(y&0xFF)<<52)|((long)(z&((1<<24)-1))<<28)|((long)(x&((1<<24)-1))<<4);//NOTE: 4 bits spare for whatever
    }

    public static int getLevel(long id) {
        return (int) ((id>>60)&0xf);
    }
    public static int getX(long id) {
        return (int) ((id<<36)>>40);
    }

    public static int getY(long id) {
        return (int) ((id<<4)>>56);
    }

    public static int getZ(long id) {
        return (int) ((id<<12)>>40);
    }

    public static String pprintPos(long pos) {
        return getLevel(pos)+"@["+getX(pos)+", "+getY(pos)+", " + getZ(pos)+"]";
    }

    //Marks a section as dirty, enqueuing it for saving and or render data rebuilding
    public void markDirty(WorldSection section) {
        this.markDirty(section, DEFAULT_UPDATE_FLAGS, 0);
    }

    public void markDirty(WorldSection section, int changeState, int neighborMsk) {
        if (!this.isLive) throw new IllegalStateException("World is not live");
        if (section.tracker != this.sectionTracker) {
            throw new IllegalStateException("Section is not from here");
        }
        var callback = this.dirtyCallback;
        if (callback != null) {
            callback.accept(section, changeState, neighborMsk);
        }
        if ((changeState&UPDATE_TYPE_DONT_SAVE)==0) {
            section.markDirty();
        }
    }

    public void addDebugData(List<String> debug) {
        //Active cache count, then the secondary (idle) cache: its count, its limit and the limit in MB (1.47.4)
        debug.add("ACC/SCC: " + this.sectionTracker.getLoadedCacheCount()+"/"+this.sectionTracker.getSecondaryCacheSize()
                + " / " + this.sectionCacheSize + " (" + (this.sectionCacheSize * SECTION_BYTES >> 20) + " MB)");
    }

    public int getActiveSectionCount() {
        return this.sectionTracker.getLoadedCacheCount();
    }

    public void free() {
        this.free(false);
    }

    //force: free even if sections are still loaded (only used as a last resort on shutdown when something leaked a ref)
    public void free(boolean force) {
        if (!this.isLive) throw new IllegalStateException();
        this.isLive = false;
        VarHandle.fullFence();
        //Cannot free while there are loaded sections
        if (this.sectionTracker.getLoadedCacheCount() != 0) {
            if (!force) {
                throw new IllegalStateException();
            }
            Logger.error("Force freeing world with " + this.sectionTracker.getLoadedCacheCount() + " loaded sections and " + this.refCount.get() + " refs");
        }
        this.refCount.set(FREED_REF_COUNT);
        this.free0();
    }

    //Atomically (with respect to acquireRef) checks the world is idle and if so frees it
    // returns true if the world was freed, on false the world is left live and untouched
    public boolean tryFreeIfIdle() {
        if (!this.tryRetireIfIdle()) return false;
        this.closeRetired();
        return true;
    }

    /**
     * 1.48.0 (M14): the first half of {@link #tryFreeIfIdle}: after true the world is dead, but its storage is still open.
     * The caller must call {@link #closeRetired} exactly once, which waits for the disk.
     */
    public boolean tryRetireIfIdle() {
        if (!this.isLive) throw new IllegalStateException();
        if (!this.isWorldIdle()) {
            return false;
        }
        //Block any new refs from being taken
        if (!this.refCount.compareAndSet(0, FREEING_REF_COUNT)) {
            return false;
        }
        //Re-check now that no refs can be taken (a ref may have been taken and released since the idle check)
        if (this.sectionTracker.getLoadedCacheCount() != 0 || TIMEOUT_MILLIS >= (System.currentTimeMillis()-this.lastActiveTime)) {
            this.refCount.set(0);
            return false;
        }
        //Refs are blocked (FREEING) and nothing is loaded: commit. isLive is never toggled back, so concurrent
        // tryAcquireRef callers only ever wait on FREEING and then see a definite live or FREED answer
        this.isLive = false;
        VarHandle.fullFence();
        if (this.sectionTracker.getLoadedCacheCount() != 0) {
            //A section was acquired without a ref in the commit window; the world is going away regardless, so free it
            // like a forced free rather than resurrecting it under callers that already saw isLive=false
            Logger.warn("Idle world had " + this.sectionTracker.getLoadedCacheCount() + " sections loaded while being freed");
        }
        this.refCount.set(FREED_REF_COUNT);
        return true;
    }

    public void closeRetired() {
        this.free0();
    }

    private void free0() {
        this.thisTracker.free();
        try {this.mapper.close();} catch (Exception e) {Logger.error(e);}
        try {this.storage.flush();} catch (Exception e) {Logger.error(e);}
        //Shutdown in this order to preserve as much data as possible
        try {this.storage.close();} catch (Exception e) {Logger.error(e);}
    }

    private static final long TIMEOUT_MILLIS = 10_000;//10 second timeout (is to long? or to short??)
    public boolean isWorldUsed() {
        if (!this.isLive) throw new IllegalStateException();
        return this.refCount.get() != 0 || this.sectionTracker.getLoadedCacheCount() != 0;
    }

    public int getRefCount() {
        int count = this.refCount.get();
        return count == FREEING_REF_COUNT || count == FREED_REF_COUNT ? 0 : count;
    }

    public boolean isWorldIdle() {
        if (this.isWorldUsed()) {
            this.lastActiveTime = System.currentTimeMillis();//Force an update if is not active
            VarHandle.fullFence();
            return false;
        }
        return TIMEOUT_MILLIS<(System.currentTimeMillis()-this.lastActiveTime);
    }

    public void markActive() {
        if (!this.isLive) return;//Freed concurrently (idle cleaner / shutdown); callers fall back on their own live checks
        this.lastActiveTime = System.currentTimeMillis();
    }

    public void acquireRef() {
        if (!this.tryAcquireRef()) throw new IllegalStateException("World is not live");
    }

    //Returns false if the world is not live (or is being freed), in which case no ref was taken
    public boolean tryAcquireRef() {
        while (true) {
            int count = this.refCount.get();
            if (count == FREEING_REF_COUNT) {
                //The idle cleaner is checking this world, wait for it to either free it or back off
                Thread.onSpinWait();
                continue;
            }
            if (count == FREED_REF_COUNT || !this.isLive) return false;
            if (this.refCount.compareAndSet(count, count + 1)) {
                break;
            }
        }
        this.lastActiveTime = System.currentTimeMillis();
        return true;
    }

    public void releaseRef() {
        if (!this.isLive) {
            //Force-freed at instance shutdown while this holder was still running; its ref no longer matters
            if (!this.loggedDeadRelease) {
                this.loggedDeadRelease = true;
                Logger.warn("Released a ref on a world that was already freed");
            }
            return;
        }
        if (this.refCount.decrementAndGet()<0) {
            throw new IllegalStateException("ref count less than 0");
        }
        //TODO: maybe dont need to tick the last active time?
        this.lastActiveTime = System.currentTimeMillis();
    }

    public boolean saveSection(WorldSection section) {
        return this.saveSection(section, false, false);
    }

    public boolean saveSection(WorldSection section, boolean nonBlocking, boolean sectionAlreadyAcquired) {
        var callback = this.saveCallback;
        if (callback != null) {
            return callback.save(this, section, nonBlocking, sectionAlreadyAcquired);
        }
        return false;
    }
}
