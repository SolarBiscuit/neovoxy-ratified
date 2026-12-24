package me.cortex.voxy.client.core.rendering.building;

import me.cortex.voxy.common.Logger;

import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import me.cortex.voxy.client.api.ext.LodShaderExtensions;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.model.IdNotYetComputedException;
import me.cortex.voxy.client.core.model.ModelBakerySubsystem;
import me.cortex.voxy.common.thread.Service;
import me.cortex.voxy.common.thread.ServiceManager;
import me.cortex.voxy.common.util.Pair;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;
import me.cortex.voxy.common.world.other.Mapper;

import java.util.List;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.StampedLock;
import java.util.function.Consumer;

//TODO: Add a render cache


//TODO: to add remove functionallity add a "defunked" variable to the build task and set it to true on remove
// and process accordingly
public class RenderGenerationService {
    //Each held section pins a 256 KB long[] while its models bake.
    // 1000 held sections was ~256 MB of heap on a big model-bake burst; 64 keeps the "skip the re-acquire"
    // win for the common case and lets the rest re-acquire from the section cache (cheap) when they retry.
    private static final int MAX_HOLDING_SECTION_COUNT = 64;

    public static final AtomicInteger MESH_FAILED_COUNTER = new AtomicInteger();
    private static final AtomicInteger COUNTER = new AtomicInteger();
    private static final class BuildTask {
        WorldSection section;
        final long position;
        boolean hasDoneModelRequestInner;
        boolean hasDoneModelRequestOuter;
        //Geometry a node is waiting on (initial/child request), as opposed to a remesh of geometry that already exists.
        // Only changed while holding taskMapLock and the task is in the map (so refineTaskCount stays exact)
        boolean refine;
        int attempts;
        int addin;
        long priority = Long.MIN_VALUE;
        private BuildTask(long position) {
            this.position = position;
        }
        private void updatePriority() {
            int unique = COUNTER.incrementAndGet();
            int lvl = WorldEngine.MAX_LOD_LAYER-WorldEngine.getLevel(this.position);
            lvl = Math.min(lvl, 3);//Make the 2 highest quality have equal priority
            //Refinement always runs before remeshes: while chunks stream in (e.g. joining a world) coarse nodes are re-dirtied
            // continuously and their remeshes would otherwise keep starving the finer meshes the renderer is waiting on
            long base = (lvl*3L + Math.min(this.attempts, 3))*2 + this.addin;//<= 25
            long cls = this.refine ? 0 : 1;
            this.priority = ((cls*32 + base) <<32) + Integer.toUnsignedLong(unique);
            this.addin = 0;
        }
    }

    private final AtomicInteger holdingSectionCount = new AtomicInteger();//Used to limit section holding

    private final AtomicInteger taskQueueCount = new AtomicInteger();
    private final AtomicInteger refineTaskCount = new AtomicInteger();//Queued tasks with refine set, drives the traversal request budget
    private final PriorityBlockingQueue<BuildTask> taskQueue = new PriorityBlockingQueue<>(5000, (a,b)-> Long.compareUnsigned(a.priority, b.priority));
    private final StampedLock taskMapLock = new StampedLock();
    private final Long2ObjectOpenHashMap<BuildTask> taskMap = new Long2ObjectOpenHashMap<>(5000);

    //Tasks whose section needs a block model that is not baked yet. They stay in taskMap, so an enqueue of their position
    // still coalesces with them
    private final ModelWaitList<BuildTask> waitingOnModel;

    private final WorldEngine world;
    private final ModelBakerySubsystem modelBakery;
    private Consumer<BuiltSection> resultConsumer;
    private final boolean emitMeshlets;

    private final Service service;

    //1.49.0 (extension API 7): sections the shader extensions want reported again, without a mesh
    private final SectionReportQueue reports = new SectionReportQueue();
    private final Service reportService;
    //Permits held at once. A service is picked by weight times its waiting jobs, so thousands of reports offered together
    // would push the meshes back; each job passes its permit on instead
    private static final int MAX_REPORT_JOBS = 16;
    private static final AtomicInteger REPORT_ERROR_LOGS = new AtomicInteger();


    /*
    public RenderGenerationService(WorldEngine world, ModelBakerySubsystem modelBakery, ServiceManager sm, boolean emitMeshlets) {
        this(world, modelBakery, sm, emitMeshlets, ()->true);
    }*/

    public RenderGenerationService(WorldEngine world, ModelBakerySubsystem modelBakery, ServiceManager sm, boolean emitMeshlets) {
        this.emitMeshlets = emitMeshlets;
        this.world = world;
        this.modelBakery = modelBakery;
        this.waitingOnModel = new ModelWaitList<>(modelBakery.factory::hasModelForBlockId);
        //Captured on the render thread with the level this renderer belongs to (a renderer is recreated per dimension);
        // worker threads must not read the global client level, which changes during a dimension switch
        var level = net.minecraft.client.Minecraft.getInstance().level;
        boolean hasSkyLight = level == null || level.dimensionType().hasSkyLight();

        this.service = sm.createService(()->{
            //Thread local instance of the factory
            var factory = new RenderDataFactory(this.world, this.modelBakery.factory, this.emitMeshlets);
            factory.setDimensionHasSkyLight(hasSkyLight);
            IntOpenHashSet seenMissed = new IntOpenHashSet(128);
            return new Pair<>(() -> {
                this.processJob(factory, seenMissed);
            }, factory::free);
        }, 10, "Section mesh generation service");
        this.reportService = sm.createServiceNoCleanup(() -> this::processReport, 1, "Section report service");
        modelBakery.factory.setModelReadyListener(this::onModelReady);
    }

    //Model factory thread (or the mesh worker whose bake request failed)
    private void onModelReady(int blockId) {
        int woken = this.waitingOnModel.wake(blockId, task -> {
            task.updatePriority();
            this.taskQueue.add(task);
            this.taskQueueCount.incrementAndGet();
        });
        for (int i = 0; i < woken; i++) {
            if (!this.service.isLive() || !this.service.execute()) break;//Shut down: shutdown() releases what is left in the queue
        }
    }

    //The block id to wait for: of all the models this section still misses, the one that was requested last
    private int findModelToWaitFor(WorldSection section, IdNotYetComputedException e) {
        final var factory = this.modelBakery.factory;
        IntOpenHashSet missing = new IntOpenHashSet();
        int previous = 0;
        for (long state : section._unsafeGetRawDataArray()) {
            int block = Mapper.getBlockId(state);
            if (block == previous) continue;
            previous = block;
            if (block != 0 && !factory.hasModelForBlockId(block)) missing.add(block);
        }
        if (e.auxData != null) {
            for (int i = 0; i < 6; i++) {
                if ((e.auxBitMsk&(1<<i))==0) continue;
                for (int j = 0; j < 32*32; j++) {
                    int block = Mapper.getBlockId(e.auxData[j+(i*32*32)]);
                    if (block == previous) continue;
                    previous = block;
                    if (block != 0 && !factory.hasModelForBlockId(block)) missing.add(block);
                }
            }
        }
        return this.modelBakery.lastRequested(missing, e.id);
    }

    private final boolean mergeWater = VoxyConfig.CONFIG.mergeLodWater;//The option reloads the renderer
    private volatile boolean mergeNearWater = !LodShaderExtensions.shadesWater();

    /**
     * Render thread, after the LOD shaders were rebuilt (a shader pack was switched, which turns extensions off and on).
     * True when water meshed so far was merged under the wrong rule and has to be remeshed.
     */
    public boolean updateWaterMerging() {
        boolean near = !LodShaderExtensions.shadesWater();
        if (near == this.mergeNearWater) return false;
        this.mergeNearWater = near;
        //Merged water near the hand-over is only wrong when an extension wants to move it; the reverse just costs quads
        return this.mergeWater;
    }

    /**
     * 1.49.0: reports these sections to the shader extensions again ({@link LodShaderExtensions#reportSection}) on the
     * worker threads. A section already waiting is not queued twice; one being reported right now is reported once more.
     */
    public void enqueueReports(it.unimi.dsi.fastutil.longs.LongList positions) {
        this.reports.addAll(positions);
        int jobs = Math.min(this.reports.size(), MAX_REPORT_JOBS) - this.reportService.numJobs();
        for (int i = 0; i < jobs; i++) {
            if (!this.reportService.execute()) return;//Shutting down: shutdown() drops what is queued
        }
    }

    private void processReport() {
        long pos = this.reports.poll();
        if (pos == SectionReportQueue.NONE) return;
        try {
            WorldSection section = this.acquireSection(pos);
            if (section != null) {
                try {
                    LodShaderExtensions.reportSection(this.world.getMapper(), section);
                } finally {
                    section.release();
                }
            }
        } catch (RuntimeException e) {
            if (REPORT_ERROR_LOGS.getAndIncrement() < 20) {
                Logger.error("Failed to report section " + WorldEngine.pprintPos(pos) + " to the LOD shader extensions", e);
            }
        } finally {
            if (this.reports.size() != 0 && this.reportService.isLive()) {
                this.reportService.execute();
            }
        }
    }

    public void setResultConsumer(Consumer<BuiltSection> consumer) {
        this.resultConsumer = consumer;
    }

    //NOTE: the biomes are always fully populated/kept up to date

    //Asks the Model system to bake all blocks that currently dont have a model
    private void computeAndRequestRequiredModels(IntOpenHashSet seenMissedIds, int bitMsk, long[] auxData) {
        final var factory = this.modelBakery.factory;
        for (int i = 0; i < 6; i++) {
            if ((bitMsk&(1<<i))==0) continue;
            for (int j = 0; j < 32*32; j++) {
                int block = Mapper.getBlockId(auxData[j+(i*32*32)]);
                if (block != 0 && !factory.hasModelForBlockId(block)) {
                    if (seenMissedIds.add(block)) {
                        this.modelBakery.requestBlockBake(block);
                    }
                }
            }
        }
    }

    private void computeAndRequestRequiredModels(IntOpenHashSet seenMissedIds, WorldSection section) {
        //Know this is... very much not safe, however it reduces allocation rates and other garbage, am sure its "fine"
        final var factory = this.modelBakery.factory;
        for (long state : section._unsafeGetRawDataArray()) {
            int block = Mapper.getBlockId(state);
            if (block != 0 && !factory.hasModelForBlockId(block)) {
                if (seenMissedIds.add(block)) {
                    this.modelBakery.requestBlockBake(block);
                }
            }
        }
    }

    private WorldSection acquireSection(long pos) {
        return this.world.acquireIfExists(pos);
    }

    private static boolean putTaskFirst(long pos) {
        //Level 3 or 4
        return WorldEngine.getLevel(pos) > 2;
    }

    //TODO: add a generated render data cache
    private void processJob(RenderDataFactory factory, IntOpenHashSet seenMissedIds) {
        BuildTask task = this.taskQueue.poll();
        if (task == null) {
            return;//Taken back out by an enqueue rollback or shutdown cleanup, which own its accounting
        }
        this.taskQueueCount.decrementAndGet();

        //long time = BuiltSection.getTime();
        boolean shouldFreeSection = true;

        {//Remove the task from the map first (before acquiring), so a failed acquire can't leave the position wedged in the map
            long stamp = this.taskMapLock.writeLock();
            boolean ours = this.taskMap.remove(task.position, task);
            if (ours && task.refine) {
                this.refineTaskCount.decrementAndGet();
            }
            this.taskMapLock.unlockWrite(stamp);
            if (!ours) {
                //Only reachable while shutting down: drop the task, releasing any section it held
                if (task.section != null) {
                    this.holdingSectionCount.decrementAndGet();
                    task.section.release();
                    task.section = null;
                }
                return;
            }
        }

        WorldSection section;
        if (task.section == null) {
            try {
                section = this.acquireSection(task.position);
            } catch (RuntimeException e) {
                //Section failed to load (corrupt/unreadable storage): emit an empty mesh so the node completes
                Logger.error("Failed to load section " + WorldEngine.pprintPos(task.position) + " for meshing", e);
                if (this.resultConsumer != null) {
                    this.resultConsumer.accept(BuiltSection.empty(task.position));
                }
                return;
            }
        } else {
            section = task.section;
        }

        if (section == null) {
            if (this.resultConsumer != null) {
                this.resultConsumer.accept(BuiltSection.empty(task.position));
            }
            return;
        }
        section.assertNotFree();
        BuiltSection mesh = null;

        //The finally releases the section on every path (including unexpected exceptions) unless the
        // requeued task took ownership of it (shouldFreeSection == false)
        try {
            try {
                factory.setFluidTopMerging(this.mergeWater, this.mergeNearWater);
                mesh = factory.generateMesh(section);
            } catch (IdNotYetComputedException e) {
                {
                    long stamp = this.taskMapLock.writeLock();
                    BuildTask other = this.taskMap.putIfAbsent(task.position, task);
                    if (other == null) {
                        if (task.refine) this.refineTaskCount.incrementAndGet();
                    } else if (task.refine && !other.refine) {
                        //Replaced by a remesh while we were building: keep the refinement status
                        other.refine = true;
                        this.refineTaskCount.incrementAndGet();
                    }
                    this.taskMapLock.unlockWrite(stamp);

                    if (other != null) {//Weve been replaced
                        //Request the block
                        if (e.isIdBlockId) {
                            //TODO: maybe move this to _after_ task as been readded to queue??
                            if (!this.modelBakery.factory.hasModelForBlockId(e.id)) {
                                if (seenMissedIds.add(e.id)) {
                                    this.modelBakery.requestBlockBake(e.id);
                                }
                            }
                        }
                        //Exchange info
                        if (task.hasDoneModelRequestInner) {
                            other.hasDoneModelRequestInner = true;
                        }
                        if (task.hasDoneModelRequestOuter) {
                            other.hasDoneModelRequestOuter = true;
                        }
                        if (task.section != null) {
                            this.holdingSectionCount.decrementAndGet();
                        }
                        task.section = null;
                        shouldFreeSection = true;
                        task = null;
                    }
                }
                if (task != null) {
                    //This is our task. It is back in the task map, so it must reach the queue below even if a model
                    // request throws: an entry left in the map but not queued blocks every later enqueue of the position
                    try {
                    //Request the block
                    if (e.isIdBlockId) {
                        //TODO: maybe move this to _after_ task as been readded to queue??
                        if (!this.modelBakery.factory.hasModelForBlockId(e.id)) {
                            if (seenMissedIds.add(e.id)) {
                                this.modelBakery.requestBlockBake(e.id);
                            }
                        }
                    }

                    if (task.hasDoneModelRequestOuter || task.hasDoneModelRequestInner) {
                        MESH_FAILED_COUNTER.incrementAndGet();
                    }

                    if (task.hasDoneModelRequestInner && task.hasDoneModelRequestOuter) {
                        task.attempts++;
                    } else {
                        if (task.hasDoneModelRequestInner) {
                            task.attempts++;//This is because it can be baking and just model thing isnt keeping up
                        }

                        if (!task.hasDoneModelRequestInner) {
                            //The reason for the extra id parameter is that we explicitly add/check against the exception id due to e.g. requesting accross a chunk boarder wont be captured in the request
                            if (e.auxData == null)//the null check this is because for it to be, the inner must already be computed
                                this.computeAndRequestRequiredModels(seenMissedIds, section);
                            task.hasDoneModelRequestInner = true;
                        }
                        //If this happens... aahaha painnnn
                        if (task.hasDoneModelRequestOuter) {
                            task.attempts++;
                        }

                        if ((!task.hasDoneModelRequestOuter) && e.auxData != null) {
                            this.computeAndRequestRequiredModels(seenMissedIds, e.auxBitMsk, e.auxData);
                            task.hasDoneModelRequestOuter = true;
                        }

                        task.addin = WorldEngine.getLevel(task.position)>2?1:0;//Single time addin which gives the models time to bake before the task executes
                    }
                    } catch (RuntimeException requestFailure) {
                        if (MESH_ERROR_LOGS.getAndIncrement() < 20) {
                            Logger.error("Model request for section " + WorldEngine.pprintPos(section.key) + " failed; retrying the mesh later", requestFailure);
                        }
                    }

                    //Keep the lock on the section, and attach it to the task, this prevents needing to re-aquire it later
                    if (task.section == null) {
                        //Reserve first, then roll back, so concurrent workers can't overshoot the cap
                        if (this.holdingSectionCount.incrementAndGet() <= MAX_HOLDING_SECTION_COUNT) {
                            task.section = section;
                            shouldFreeSection = false;
                        } else {
                            this.holdingSectionCount.decrementAndGet();
                        }
                    } else {
                        shouldFreeSection = false;
                    }

                    //1.47.0: wait for the model instead of building this mesh again and again until it is baked. A missing
                    // fluid model (isIdBlockId false) only names a client id, so that one is still retried
                    boolean parked = false;
                    if (e.isIdBlockId) {
                        int waitFor = this.findModelToWaitFor(section, e);
                        task.addin = 0;//Was a head start for the bakes, which are done by the time it is woken
                        parked = this.waitingOnModel.park(waitFor, task);
                    }
                    if (!parked) {
                        task.updatePriority();
                        this.taskQueue.add(task);
                        this.taskQueueCount.incrementAndGet();

                        if (this.service.isLive()) {//Only execute if were not dead
                            this.service.execute();//Since we put in queue, release permit
                        }
                    }
                    //Handed over: another worker may already run it, so the finally below must not look at its section
                    task = null;
                }
            } catch (RuntimeException e) {
                //Any other meshing failure (odd model, border case, Bathymetry sampler): the task is already out of the
                // map, so without a result the node would wait for this mesh forever and stay a hole. Complete it empty
                if (MESH_ERROR_LOGS.getAndIncrement() < 20) {
                    Logger.error("Failed to mesh section " + WorldEngine.pprintPos(section.key) + ", emitting an empty mesh", e);
                }
                mesh = BuiltSection.emptyWithChildren(section.key, section.getRenderChildMask());//keep the child mask so refinement below continues
            }
        } finally {
            if (shouldFreeSection) {
                if (task != null && task.section != null) {
                    this.holdingSectionCount.decrementAndGet();
                }
                section.release();
            }
        }

        if (mesh != null) {//If the mesh is null it means it didnt finish, so dont submit
            if (this.resultConsumer != null) {
                try {
                    this.resultConsumer.accept(mesh);
                } catch (RuntimeException e) {
                    mesh.free();//never handed over: free its native buffers
                    throw e;
                }
            } else {
                mesh.free();
            }
        }
    }

    private static final java.util.concurrent.atomic.AtomicInteger MESH_ERROR_LOGS = new java.util.concurrent.atomic.AtomicInteger();


    //Set while enqueueTask(long, true) runs the shared body below
    private static final ThreadLocal<Boolean> REFINE_ENQUEUE = new ThreadLocal<>();

    //refine: geometry a node is waiting on (initial mesh / child request), scheduled ahead of remeshes
    public void enqueueTask(long pos, boolean refine) {
        if (!refine) {
            this.enqueueTask(pos);
            return;
        }
        REFINE_ENQUEUE.set(Boolean.TRUE);
        try {
            this.enqueueTask(pos);
        } finally {
            REFINE_ENQUEUE.remove();
        }
    }

    //Remesh of a section that already has geometry (or a refinement, via the overload above).
    // The taskQueue.add must stay in this exact method: Voxy Server Side's required strict mixin redirects it in enqueueTask(J)V
    public void enqueueTask(long pos) {
        if (!this.service.isLive()) {
            return;
        }
        boolean refine = REFINE_ENQUEUE.get() != null;
        boolean isOurs = false;
        long stamp = this.taskMapLock.writeLock();
        BuildTask task = this.taskMap.get(pos);
        if (task == null) {
            task = new BuildTask(pos);
            task.refine = refine;
            this.taskMap.put(pos, task);
            isOurs = true;
            if (refine) this.refineTaskCount.incrementAndGet();
        } else if (refine && !task.refine) {
            //Already queued as a remesh; it keeps its queue position (re-sorting is O(n)) but now counts as refinement
            task.refine = true;
            this.refineTaskCount.incrementAndGet();
        }
        this.taskMapLock.unlockWrite(stamp);

        if (isOurs) {//If its not ours we dont care about it
            //Set priority and insert into queue and execute
            task.updatePriority();
            this.taskQueue.add(task);
            this.taskQueueCount.incrementAndGet();
            if (!this.service.execute()) {
                //Shut down between the isLive check and here: take the task back out so it doesn't linger.
                // Whoever removes it from the queue owns its map entry, so only touch the map if we did
                if (this.taskQueue.remove(task)) {
                    this.taskQueueCount.decrementAndGet();
                    stamp = this.taskMapLock.writeLock();
                    if (this.taskMap.remove(pos, task) && task.refine) this.refineTaskCount.decrementAndGet();
                    this.taskMapLock.unlockWrite(stamp);
                }
            }
        }
    }

    /*
    public void enqueueTask(int lvl, int x, int y, int z) {
        this.enqueueTask(WorldEngine.getWorldSectionId(lvl, x, y, z));
    }
    */

    public void shutdown() {
        //Waits for running reports: no extension is called for this world afterwards (LodShaderExtension.onWorldClosed)
        this.reports.clear();
        this.reportService.shutdown();

        //Steal and free as much work as possible
        while (this.service.numJobs() != 0) {
            int i = this.service.drain();
            if (i == 0) break;
            {
                long stamp = this.taskMapLock.writeLock();
                for (int j = 0; j < i; j++) {
                    var task = this.taskQueue.poll();
                    if (task == null) break;//Raced with an enqueue rollback, which did its own accounting
                    this.taskQueueCount.decrementAndGet();
                    if (task.section != null) {
                        task.section.release();
                        this.holdingSectionCount.decrementAndGet();
                    }
                    if (this.taskMap.remove(task.position, task) && task.refine) this.refineTaskCount.decrementAndGet();
                }
                this.taskMapLock.unlockWrite(stamp);
            }
        }

        //Shutdown the threads
        this.service.shutdown();

        //Cleanup any remaining data. Parked tasks first: after the close a late onModelReady finds nothing to queue
        this.waitingOnModel.close(parked -> {
            this.taskQueue.add(parked);
            this.taskQueueCount.incrementAndGet();
        });
        BuildTask task;
        while ((task = this.taskQueue.poll()) != null) {
            this.taskQueueCount.decrementAndGet();
            if (task.section != null) {
                task.section.release();
                this.holdingSectionCount.decrementAndGet();
            }

            long stamp = this.taskMapLock.writeLock();
            if (this.taskMap.remove(task.position, task) && task.refine) this.refineTaskCount.decrementAndGet();
            this.taskMapLock.unlockWrite(stamp);
        }
        if (this.taskQueueCount.get() != 0) {
            Logger.warn("Render generation service shut down with " + this.taskQueueCount.get() + " tasks unaccounted for");
        }
    }

    private long lastChangedTime = 0;
    public void addDebugData(List<String> debug) {
        if (System.currentTimeMillis()-this.lastChangedTime > 100) {
            MESH_FAILED_COUNTER.set(0);
            this.lastChangedTime = System.currentTimeMillis();
        }
        debug.add("RSSQ/WM/RFQ/TFC: " + this.taskQueueCount.get() + "/" + this.waitingOnModel.size() + "/" + this.refineTaskCount.get() + "/" + MESH_FAILED_COUNTER.get());//render section service queue, tasks waiting on a block model, refinement tasks in both, Task Fail Counter

    }

    //Queued meshes and those waiting on a block model (the model bake budget is raised while there are any)
    public int getTaskCount() {
        return this.taskQueueCount.get() + this.waitingOnModel.size();
    }

    //Queued meshes that nodes are waiting on (initial meshes and child requests), excludes remeshes of existing geometry
    public int getRefineTaskCount() {
        return this.refineTaskCount.get();
    }
}
