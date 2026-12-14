package me.cortex.voxy.client.core.model;


import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import me.cortex.voxy.client.VoxyClient;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.world.other.Mapper;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;

public class ModelBakerySubsystem {
    //Redo to just make it request the block faces with the async texture download stream which
    // basicly solves all the render stutter due to the baking

    private final ModelStore storage = new ModelStore();
    public final ModelFactory factory;
    private final Mapper mapper;

    private final Thread processingThread;
    private volatile boolean isRunning = true;
    private volatile Throwable processingThreadException;
    private boolean loggedProcessingThreadException;
    public ModelBakerySubsystem(Mapper mapper) {
        this.mapper = mapper;
        try {
            this.factory = new ModelFactory(mapper, this.storage);
        } catch (Throwable e) {
            //VoxyRenderSystem never receives this subsystem, so its GL store would leak on every failed creation
            this.storage.free();
            throw e;
        }
        this.processingThread = new Thread(()->{//TODO replace this with something good/integrate it into the async processor so that we just have less threads overall
            //Per-model failures are contained in ModelFactory; the running check lets shutdown() join promptly
            // instead of waiting for the whole bake queue (the remainder is discarded by factory.free()).
            while (this.isRunning) {
                while (this.isRunning && this.factory.processAllThings(() -> this.isRunning));
                LockSupport.park();
            }
        }, "Model factory processor");
        this.processingThread.setUncaughtExceptionHandler((t,e)->{
            this.isRunning = false;
            if (e == null) {
                e = new RuntimeException("unhandled excpetion not added");
            }
            this.processingThreadException = e;
        });
        this.processingThread.setDaemon(true);//A missed shutdown (crash mid-reload) must not keep the JVM alive on exit
        this.processingThread.start();
    }

    public void tick(long totalBudget) {
        var processingException = this.processingThreadException;
        if (processingException != null && !this.loggedProcessingThreadException) {
            //Log once and keep running degraded (no new bakes); rethrowing here every frame crashed the game
            this.loggedProcessingThreadException = true;
            Logger.error("LOD model factory thread died; new block models will not be baked until the LOD renderer is reloaded", processingException);
        }
        this.factory.processUploads(totalBudget);
        if (this.factory.pollBiomeColourChange()) {
            LockSupport.unpark(this.processingThread);
        }
    }

    public void drainBlendPalette() {
        this.factory.drainBlendPalette();
    }

    public void shutdown() {
        this.isRunning = false;
        LockSupport.unpark(this.processingThread);
        try {
            this.processingThread.join();
        } catch (InterruptedException e) {
            throw new RuntimeException(e);
        }

        this.factory.free();
        this.storage.free();
    }

    //This is on this side only and done like this as only worker threads call this code
    private final ReentrantLock seenIdsLock = new ReentrantLock();
    private final ReentrantLock enqueueLock = new ReentrantLock();
    private final Int2IntOpenHashMap seenIds = new Int2IntOpenHashMap(6000);//Block id -> how many ids were requested before it
    {
        this.seenIds.defaultReturnValue(-1);
    }

    /**
     * The id among {@code ids} that was requested last, or {@code fallback}. Models bake in request order, so once it has
     * its model the others (almost always) do too, and a mesh missing many models is retried once instead of once per model.
     */
    public int lastRequested(IntOpenHashSet ids, int fallback) {
        this.seenIdsLock.lock();
        try {
            int last = fallback;
            int order = this.seenIds.get(fallback);
            for (var iterator = ids.iterator(); iterator.hasNext(); ) {
                int id = iterator.nextInt();
                int requested = this.seenIds.get(id);
                if (requested > order) {
                    order = requested;
                    last = id;
                }
            }
            return last;
        } finally {
            this.seenIdsLock.unlock();
        }
    }

    public void requestBlockBake(int blockId) {
        if (this.mapper.getBlockStateCount() <= blockId) {
            Logger.error("Error, got bakeing request for out of range state id. StateId: " + blockId + " max id: " + this.mapper.getBlockStateCount(), new Exception());
            return;
        }
        this.seenIdsLock.lock();
        try {
            if (this.seenIds.putIfAbsent(blockId, this.seenIds.size()) != -1) {
                return;
            }
        } finally {
            this.seenIdsLock.unlock();
        }
        //1.47.0: released on every path; an exception here (a modded state) left the lock held and blocked every mesh worker.
        // The block then gets the empty model, like one whose bake throws, so the meshes waiting on it can finish
        Throwable failure = null;
        this.enqueueLock.lock();
        try {
            this.factory.addEntry(blockId);
        } catch (RuntimeException | LinkageError e) {
            failure = e;
        } finally {
            this.enqueueLock.unlock();
        }
        if (failure != null) {
            this.factory.handleFailedEntry(blockId, failure);
        }
        LockSupport.unpark(this.processingThread);
    }

    public void addBiome(Mapper.BiomeEntry biomeEntry) {
        this.factory.addBiome(biomeEntry);
        LockSupport.unpark(this.processingThread);
    }

    public void addDebugData(List<String> debug) {
        debug.add(String.format("IF/MC: %03d, %04d", this.factory.getInflightCount(),  this.factory.getBakedCount()));//Model bake queue/in flight/model baked count
    }

    public ModelStore getStore() {
        return this.storage;
    }

    public boolean areQueuesEmpty() {
        return this.factory.areQueuesEmpty();//Every frame: no queue counting
    }

    public int getProcessingCount() {
        return this.factory.getInflightCount();
    }
}
