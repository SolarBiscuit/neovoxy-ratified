package me.cortex.voxy.common.world.service;

import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.thread.Service;
import me.cortex.voxy.common.thread.ServiceManager;
import me.cortex.voxy.common.voxelization.ILightingSupplier;
import me.cortex.voxy.common.voxelization.VoxelizedSection;
import me.cortex.voxy.common.voxelization.WorldConversionFactory;
import me.cortex.voxy.common.voxelization.WorldVoxilizedSectionMipper;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldUpdater;
import me.cortex.voxy.commonImpl.VoxyCommon;
import me.cortex.voxy.commonImpl.WorldIdentifier;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.lighting.LayerLightSectionStorage;
import org.jetbrains.annotations.NotNull;

import java.util.concurrent.ConcurrentLinkedDeque;

/** 1.20.1 Forge 的区段摄取服务；队列任务始终携带世界引用。
 * VSS (voxy-server-side-forge) calls {@link #enqueueIngest}, {@link #tryIngestChunk},
 * {@link #tryAutoIngestChunk} and {@link #rawIngest}. Do not rename these methods or
 * {@link me.cortex.voxy.common.world.WorldEngine} / {@link me.cortex.voxy.common.world.WorldUpdater#insertUpdate}.
 */
public class VoxelIngestService {
    private static final ThreadLocal<VoxelizedSection> SECTION_CACHE = ThreadLocal.withInitial(VoxelizedSection::createEmpty);
    private final Service service;
    //onIngested: run on the worker once the section was written into the world (never for entries dropped at shutdown)
    private record IngestSection(int cx, int cy, int cz, WorldEngine world, LevelChunkSection section, DataLayer blockLight, DataLayer skyLight, Runnable onIngested){}
    private final ConcurrentLinkedDeque<IngestSection> ingestQueue = new ConcurrentLinkedDeque<>();
    //Diagnostics (/voxy debug record): ingested sections, all-air sections without light (stored as light 0) and
    // sections with blocks but no sky light layer (their sky light is stored as 0)
    public static final java.util.concurrent.atomic.AtomicLong DIAG_SECTIONS = new java.util.concurrent.atomic.AtomicLong();
    public static final java.util.concurrent.atomic.AtomicLong DIAG_AIR_NO_LIGHT = new java.util.concurrent.atomic.AtomicLong();
    public static final java.util.concurrent.atomic.AtomicLong DIAG_BLOCKS_NO_SKY = new java.util.concurrent.atomic.AtomicLong();

    public VoxelIngestService(ServiceManager pool) {
        this.service = pool.createServiceNoCleanup(()->this::processJob, 5000, "Ingest service");
    }

    private void processJob() {
        var task = this.ingestQueue.poll();
        if (task == null) {
            return;//Entry was reclaimed by a failed submit/shutdown drain
        }
        try {
            var section = task.section;
            var vs = SECTION_CACHE.get().setPosition(task.cx, task.cy, task.cz);

            DIAG_SECTIONS.incrementAndGet();
            if (task.skyLight == null && !section.hasOnlyAir()) DIAG_BLOCKS_NO_SKY.incrementAndGet();
            if (section.hasOnlyAir() && task.blockLight == null && task.skyLight == null) {//If the chunk section has lighting data, propagate it
                DIAG_AIR_NO_LIGHT.incrementAndGet();
                WorldUpdater.insertUpdate(task.world, vs.zero());
            } else {
                VoxelizedSection csec = WorldConversionFactory.convert(
                        vs,
                        task.world.getMapper(),
                        section.getStates(),
                        section.getBiomes(),
                        getLightingSupplier(task)
                );
                WorldVoxilizedSectionMipper.mipSection(csec, task.world.getMapper());
                WorldUpdater.insertUpdate(task.world, csec);
            }
            if (task.onIngested != null) {
                task.onIngested.run();
            }
        } finally {
            //Release the ref we had acquired for the world
            task.world.releaseRef();
        }
    }

    @NotNull
    private static ILightingSupplier getLightingSupplier(IngestSection task) {
        //1.45.1: decoded once per section into a per-thread array (byte-identical to the suppliers below, kept as the
        // reference implementation for the verification harness)
        return LIGHT_SCRATCH.get().fill(task.skyLight, task.blockLight);
    }

    private static final ThreadLocal<me.cortex.voxy.common.voxelization.ArrayLightingSupplier> LIGHT_SCRATCH =
            ThreadLocal.withInitial(me.cortex.voxy.common.voxelization.ArrayLightingSupplier::new);

    /** Reference (pre-1.45.1) per-voxel supplier: same output as {@link #getLightingSupplier}. */
    static ILightingSupplier referenceLightingSupplier(IngestSection task) {
        ILightingSupplier supplier = (x,y,z) -> (byte) 0;
        var sla = task.skyLight;
        var bla = task.blockLight;
        boolean sl = sla != null && !sla.isEmpty();
        boolean bl = bla != null && !bla.isEmpty();
        if (sl || bl) {
            if (sl && bl) {
                supplier = (x,y,z)-> {
                    int block = Math.min(15,bla.get(x, y, z));
                    int sky = Math.min(15,sla.get(x, y, z));
                    return (byte) (sky|(block<<4));
                };
            } else if (bl) {
                supplier = (x,y,z)-> {
                    int block = Math.min(15,bla.get(x, y, z));
                    int sky = 0;
                    return (byte) (sky|(block<<4));
                };
            } else {
                supplier = (x,y,z)-> {
                    int block = 0;
                    int sky = Math.min(15,sla.get(x, y, z));
                    return (byte) (sky|(block<<4));
                };
            }
        }
        return supplier;
    }

    private static boolean shouldIngestSection(LevelChunkSection section, int cx, int cy, int cz) {
        return true;
    }

    public boolean enqueueIngest(WorldEngine engine, LevelChunk chunk) {
        if (!this.service.isLive()) {
            return false;
        }
        if (!engine.isLive()) {
            return false;//Freed concurrently (idle cleaner / shutdown); external callers (VSS network threads) must not get an exception
        }

        //Hold a ref while we build the entries, so the world cannot be idle-freed between the live check and queueing
        if (!engine.tryAcquireRef()) {
            return false;
        }
        try {
            return this.enqueueIngest0(engine, chunk);
        } finally {
            engine.releaseRef();
        }
    }

    private boolean enqueueIngest0(WorldEngine engine, LevelChunk chunk) {
        engine.markActive();

        var lightingProvider = chunk.getLevel().getLightEngine();
        boolean gotLighting = false;

        int i = chunk.getMinSection() - 1;
        boolean allEmpty = true;
        for (var section : chunk.getSections()) {
            i++;
            if (section == null || !shouldIngestSection(section, chunk.getPos().x, i, chunk.getPos().z)) continue;
            allEmpty&=section.hasOnlyAir();
            //if (section.isEmpty()) continue;
            var pos = SectionPos.of(chunk.getPos(), i);
            if (lightingProvider.getDebugSectionType(LightLayer.SKY, pos) != LayerLightSectionStorage.SectionType.LIGHT_AND_DATA && lightingProvider.getDebugSectionType(LightLayer.BLOCK, pos) != LayerLightSectionStorage.SectionType.LIGHT_AND_DATA)
                continue;
            gotLighting = true;
        }

        if (allEmpty&&!gotLighting) {
            //Special case all empty chunk columns, we need to clear it out
            i = chunk.getMinSection() - 1;
            for (var section : chunk.getSections()) {
                i++;
                if (section == null || !shouldIngestSection(section, chunk.getPos().x, i, chunk.getPos().z)) continue;
                if (!this.submit(new IngestSection(chunk.getPos().x, i, chunk.getPos().z, engine, section, null, null, null))) {
                    break;//Shutting down (or the world died), abort
                }
            }
        }

        if (!gotLighting) {
            return false;
        }

        var blp = lightingProvider.getLayerListener(LightLayer.BLOCK);
        var slp = lightingProvider.getLayerListener(LightLayer.SKY);


        i = chunk.getMinSection() - 1;
        for (var section : chunk.getSections()) {
            i++;
            if (section == null || !shouldIngestSection(section, chunk.getPos().x, i, chunk.getPos().z)) continue;
            //if (section.isEmpty()) continue;
            var pos = SectionPos.of(chunk.getPos(), i);

            var bl = blp.getDataLayerData(pos);
            if (bl != null) {
                bl = bl.copy();
            }

            var sl = slp.getDataLayerData(pos);
            if (sl != null) {
                sl = sl.copy();
            }

            //If its null for either, assume failure to obtain lighting and ignore section
            //if (blNone && slNone) {
            //    continue;
            //}
            //TODO: fixme, this is technically not safe todo on the chunk load ingest, we need to copy the section data so it cant be modified while being read
            if (!this.submit(new IngestSection(chunk.getPos().x, i, chunk.getPos().z, engine, section, bl, sl, null))) {
                break;//Shutting down (or the world died), abort
            }
        }
        return true;
    }

    //Acquires a world ref for the entry, queues it and submits a job for it
    // returns false (with the ref released exactly once) if the service is stopping or the world is no longer live
    private boolean submit(IngestSection entry) {
        if (!this.service.isLive()) {
            return false;
        }
        //Workers must never read the live section: a chunk resend reuses its PalettedContainer data in place and palette
        // growth briefly leaves null entries, which got persisted as wrong blocks or air. Copy it on the calling thread
        LevelChunkSection snapshot;
        try {
            //(PalettedContainerRO.recreate() would build an empty single-biome container, so copy the real container)
            var biomes = entry.section.getBiomes();
            if (biomes instanceof net.minecraft.world.level.chunk.PalettedContainer<net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> container) {
                biomes = container.copy();
            }
            snapshot = new LevelChunkSection(entry.section.getStates().copy(), biomes);
        } catch (RuntimeException e) {
            Logger.error("Failed to snapshot section " + entry.cx + "," + entry.cy + "," + entry.cz + " for ingest", e);
            return false;
        }
        entry = new IngestSection(entry.cx, entry.cy, entry.cz, entry.world, snapshot, entry.blockLight, entry.skyLight, entry.onIngested);
        if (!entry.world.tryAcquireRef()) {//This is not great but dont really have a better solution as all the others have there own problem
            return false;
        }
        this.ingestQueue.add(entry);
        boolean submitted;
        try {
            submitted = this.service.execute();
        } catch (Exception e) {
            Logger.error("Executing had an error: assume shutting down, aborting",e);
            submitted = false;
        }
        if (!submitted) {
            //Only release if we removed our exact entry, else the shutdown drain (or a worker) already took it and released it
            if (this.ingestQueue.removeLastOccurrence(entry)) {
                entry.world.releaseRef();//we must manually release
            }
            return false;
        }
        return true;
    }

    public int getTaskCount() {
        return this.service.numJobs();
    }

    public void shutdown() {
        this.service.shutdown();
        IngestSection entry;
        while ((entry = this.ingestQueue.poll()) != null) {
            //We need to manually release all our world locks
            entry.world.releaseRef();
        }

    }

    //Utility method to ingest a chunk into the given WorldIdentifier or world
    public static boolean tryIngestChunk(WorldIdentifier worldId, LevelChunk chunk) {
        if (worldId == null) return false;
        var instance = VoxyCommon.getInstance();
        if (instance == null) return false;
        if (!instance.isIngestEnabled(worldId)) return false;
        var engine = instance.getOrCreate(worldId);
        if (engine == null) return false;
        return instance.getIngestService().enqueueIngest(engine, chunk);
    }

    //Try to automatically ingest the chunk into the correct world
    public static boolean tryAutoIngestChunk(LevelChunk chunk) {
        return tryIngestChunk(WorldIdentifier.of(chunk.getLevel()), chunk);
    }

    private boolean rawIngest0(WorldEngine engine, LevelChunkSection section, int x, int y, int z, DataLayer bl, DataLayer sl, Runnable onIngested) {
        if (!this.service.isLive()) {
            return false;
        }
        return this.submit(new IngestSection(x, y, z, engine, section, bl, sl, onIngested));
    }

    public static boolean rawIngest(WorldIdentifier id, LevelChunkSection section, int x, int y, int z, DataLayer bl, DataLayer sl) {
        if (id == null) return false;
        var engine = id.getOrCreateEngine();
        if (engine == null) return false;
        return rawIngest(engine, section, x, y, z, bl, sl);
    }

    public static boolean rawIngest(WorldEngine engine, LevelChunkSection section, int x, int y, int z, DataLayer bl, DataLayer sl) {
        return rawIngest(engine, section, x, y, z, bl, sl, null);
    }

    /**
     * Like {@link #rawIngest(WorldEngine, LevelChunkSection, int, int, int, DataLayer, DataLayer)}; {@code onIngested}
     * runs on an ingest worker once the section is written into the world. It never runs for a section that was
     * skipped (false returned) or dropped by a shutdown before a worker took it.
     */
    public static boolean rawIngest(WorldEngine engine, LevelChunkSection section, int x, int y, int z, DataLayer bl, DataLayer sl, Runnable onIngested) {
        if (!shouldIngestSection(section, x, y, z)) return false;
        if (engine.instanceIn == null) return false;
        if (!engine.instanceIn.isIngestEnabled(null)) return false;//TODO: dont pass in null
        return engine.instanceIn.getIngestService().rawIngest0(engine, section, x, y, z, bl, sl, onIngested);
    }
}
