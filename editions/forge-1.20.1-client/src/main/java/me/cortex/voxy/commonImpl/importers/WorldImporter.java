package me.cortex.voxy.commonImpl.importers;

import com.mojang.serialization.Codec;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.thread.Service;
import me.cortex.voxy.common.thread.ServiceManager;
import me.cortex.voxy.common.util.MemoryBuffer;
import me.cortex.voxy.common.util.Pair;
import me.cortex.voxy.common.util.UnsafeUtil;
import me.cortex.voxy.common.voxelization.VoxelizedSection;
import me.cortex.voxy.common.voxelization.WorldConversionFactory;
import me.cortex.voxy.common.voxelization.WorldVoxilizedSectionMipper;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldUpdater;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraft.world.level.chunk.storage.RegionFileVersion;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipFile;
import org.lwjgl.system.MemoryUtil;

import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;

import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipFile;
import org.lwjgl.system.MemoryUtil;

import com.mojang.serialization.Codec;

import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.thread.Service;
import me.cortex.voxy.common.thread.ServiceManager;
import me.cortex.voxy.common.util.MemoryBuffer;
import me.cortex.voxy.common.util.Pair;
import me.cortex.voxy.common.util.UnsafeUtil;
import me.cortex.voxy.common.voxelization.VoxelizedSection;
import me.cortex.voxy.common.voxelization.WorldConversionFactory;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldUpdater;
import me.cortex.voxy.commonImpl.importers.IDataImporter.ICompletionCallback;
import me.cortex.voxy.commonImpl.importers.IDataImporter.IUpdateCallback;
import net.minecraft.core.Holder;
import net.minecraft.core.IdMap;
import net.minecraft.core.registries.Registries;
import net.minecraft.core.Registry;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.minecraft.world.level.chunk.PalettedContainerRO.PackedData;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraft.world.level.chunk.storage.RegionFileVersion;

public class WorldImporter implements IDataImporter {
    private final WorldEngine world;
    private final PalettedContainerRO<Holder<Biome>> defaultBiomeProvider;
    private final Codec<PalettedContainerRO<Holder<Biome>>> biomeCodec;
    private final Codec<PalettedContainer<BlockState>> blockStateCodec;
    private final int minBuildHeight;
    private final int heightmapBits;
    private final AtomicInteger estimatedTotalChunks = new AtomicInteger();//Slowly converges to the true value
    private final AtomicInteger totalChunks = new AtomicInteger();
    private final AtomicInteger chunksProcessed = new AtomicInteger();

    private final ConcurrentLinkedDeque<Runnable> jobQueue = new ConcurrentLinkedDeque<>();
    private final Service service;

    private volatile boolean isRunning;

    public WorldImporter(WorldEngine worldEngine, Level mcWorld, ServiceManager sm, BooleanSupplier runChecker) {
        this.world = worldEngine;
        this.minBuildHeight = mcWorld.getMinBuildHeight();
        this.heightmapBits = 32 - Integer.numberOfLeadingZeros(mcWorld.getHeight());

        var biomeRegistry = mcWorld.registryAccess().registryOrThrow(Registries.BIOME);
        var defaultBiome = biomeRegistry.getHolder(Biomes.PLAINS).orElseThrow();
        this.defaultBiomeProvider = new PalettedContainerRO<>() {
            @Override
            public Holder<Biome> get(int x, int y, int z) {
                return defaultBiome;
            }

            @Override
            public void getAll(Consumer<Holder<Biome>> action) {

            }

            @Override
            public void write(FriendlyByteBuf buf) {

            }

            @Override
            public int getSerializedSize() {
                return 0;
            }

            @Override
            public boolean maybeHas(Predicate<Holder<Biome>> predicate) {
                return false;
            }

            @Override
            public void count(PalettedContainer.CountConsumer<Holder<Biome>> counter) {

            }

            @Override
            public PalettedContainer<Holder<Biome>> recreate() {
                return null;
            }

            @Override
            public PackedData<Holder<Biome>> pack(IdMap<Holder<Biome>> idMap, PalettedContainer.Strategy strategy) {
                return null;
            }
        };

        this.biomeCodec = PalettedContainer.codecRO(biomeRegistry.asHolderIdMap(), biomeRegistry.holderByNameCodec(), PalettedContainer.Strategy.SECTION_BIOMES, biomeRegistry.getHolderOrThrow(Biomes.PLAINS));
        this.blockStateCodec = PalettedContainer.codecRW(Block.BLOCK_STATE_REGISTRY, BlockState.CODEC, PalettedContainer.Strategy.SECTION_STATES, Blocks.AIR.defaultBlockState());;

        //Created last so a failure above cant leak a registered service
        this.service = sm.createService(()->new Pair<>(()->{
            var job = this.jobQueue.poll();//1.47.6: null once shutdown drained the queue
            if (job != null) job.run();
        }, ()->{}), 3, "World importer", runChecker);
    }


    @Override
    public void runImport(IUpdateCallback updateCallback, ICompletionCallback completionCallback) {
        if (this.isRunning) {
            throw new IllegalStateException();
        }
        if (this.worker == null) {//Can happen if no files (e.g. path does not exist)
            this.noRegionFiles = true;
            Logger.warn("World importer found no region files to import");
            //No world ref was acquired, so only the service needs to be shut down
            if (!this.isShutdown.getAndSet(true)) {
                if (this.service.isLive()) {
                    this.service.shutdown();
                }
            }
            this.closeZip();
            completionCallback.onCompletion(0);
            return;
        }
        this.isRunning = true;
        this.world.acquireRef();
        this.holdsWorldRef.set(true);
        this.updateCallback = updateCallback;
        this.completionCallback = completionCallback;
        this.worker.start();
    }

    @Override
    public WorldEngine getEngine() {
        return this.world;
    }

    /**
     * True if the import completed without doing anything because no region files were found
     */
    public boolean foundNoRegionFiles() {
        return this.noRegionFiles;
    }

    private final AtomicBoolean isShutdown = new AtomicBoolean();
    private final AtomicBoolean holdsWorldRef = new AtomicBoolean();
    private volatile boolean noRegionFiles;
    private volatile ZipFile zipFile;

    public void shutdown() {
        if (this.isShutdown.getAndSet(true)) {
            return;
        }
        this.isRunning = false;
        var worker = this.worker;
        if (worker != null && worker != Thread.currentThread() && worker.isAlive()) {
            try {
                worker.join();
            } catch (InterruptedException e) {
                throw new RuntimeException(e);
            }
        }
        this.releaseResources();
    }

    //Must only be called by whoever won the isShutdown flag
    private void releaseResources() {
        if (this.service.isLive()) {
            this.service.shutdown();
        }
        if (this.holdsWorldRef.getAndSet(false)) {
            this.world.releaseRef();
        }
        //Free all the remaining entries by running the lambda
        Runnable job;
        while ((job = this.jobQueue.poll()) != null) {
            job.run();
        }
        this.closeZip();
    }

    private void closeZip() {
        var zip = this.zipFile;
        this.zipFile = null;
        if (zip != null) {
            try {
                zip.close();
            } catch (IOException e) {
                Logger.error("Failed to close import zip file", e);
            }
        }
    }

    private interface IImporterMethod <T> {
        void importRegion(T file) throws Exception;
    }

    private volatile Thread worker;
    private IUpdateCallback updateCallback;
    private ICompletionCallback completionCallback;
    public void importRegionDirectoryAsync(File directory) {
        var files = directory.listFiles((dir, name) -> {
            var sections = name.split("\\.");
            if (sections.length != 4 || (!sections[0].equals("r")) || (!sections[3].equals("mca"))) {
                Logger.error("Unknown file: " + name);
                return false;
            }
            return true;
        });
        if (files == null || files.length == 0) {
            return;
        }
        Arrays.sort(files, File::compareTo);
        this.importRegionsAsync(files, this::importRegionFile);
    }

    public void importZippedRegionDirectoryAsync(File zip, String innerDirectory) {
        try {
            innerDirectory = innerDirectory.replace("\\\\", "\\").replace("\\", "/");
            final var file = new ZipFile(zip);
            this.zipFile = file;//Closed when the worker finishes or on shutdown
            ArrayList<ZipArchiveEntry> regions = new ArrayList<>();
            for (var e = file.getEntries(); e.hasMoreElements();) {
                var entry = e.nextElement();
                if (entry.isDirectory()||!entry.getName().startsWith(innerDirectory)) {
                    continue;
                }
                var parts = entry.getName().split("/");
                var name = parts[parts.length-1];
                var sections = name.split("\\.");
                if (sections.length != 4 || (!sections[0].equals("r")) || (!sections[3].equals("mca"))) {
                    Logger.error("Unknown file: " + name);
                    continue;
                }
                regions.add(entry);
            }
            if (regions.isEmpty()) {
                this.closeZip();
                return;
            }
            this.importRegionsAsync(regions.toArray(ZipArchiveEntry[]::new), (entry)->{
                if (entry.getSize() <= 0) {
                    return;
                }
                if (entry.getSize() > MAX_REGION_BYTES) {//1.47.6: the declared size was allocated as is
                    Logger.error("Skipping " + entry.getName() + ": " + entry.getSize() + " bytes");
                    return;
                }
                var buf = new MemoryBuffer(entry.getSize());
                try {
                    try (var channel = Channels.newChannel(file.getInputStream(entry))) {
                        var bb = buf.asByteBuffer();
                        while (bb.hasRemaining()) {
                            if (channel.read(bb) < 0) {
                                break;
                            }
                        }
                        if (bb.hasRemaining()) {
                            throw new IllegalStateException("Could not read full zip entry");
                        }
                    }

                    var parts = entry.getName().split("/");
                    var name = parts[parts.length-1];
                    var sections = name.split("\\.");

                    try {
                        this.importRegion(buf, Integer.parseInt(sections[1]), Integer.parseInt(sections[2]));
                    } catch (NumberFormatException e) {
                        Logger.error("Invalid format for region position, x: \""+sections[1]+"\" z: \"" + sections[2] + "\" skipping region");
                    }
                } finally {
                    buf.free();
                }
            });
        } catch (Exception e) {
            this.closeZip();
            throw new RuntimeException(e);
        }

    }

    private <T> void importRegionsAsync(T[] regionFiles, IImporterMethod<T> importer) {
        this.totalChunks.set(0);
        this.estimatedTotalChunks.set(0);
        this.chunksProcessed.set(0);
        this.worker = new Thread(() -> {
            try {
                this.estimatedTotalChunks.addAndGet(regionFiles.length*1024);
                for (var file : regionFiles) {
                    this.estimatedTotalChunks.addAndGet(-1024);
                    try {
                        importer.importRegion(file);
                    } catch (Exception e) {
                        //A single unreadable region should not abort (and leak) the whole import
                        Logger.error("Failed to import region " + file + ", skipping", e);
                    }
                    while ((this.totalChunks.get()-this.chunksProcessed.get() > 10_000) && this.isRunning) {
                        Thread.sleep(1);
                    }
                    if (!this.isRunning) {
                        this.service.blockTillEmpty();
                        return;
                    }
                }
                this.service.blockTillEmpty();
                while (this.chunksProcessed.get() != this.totalChunks.get() && this.isRunning) {
                    Thread.yield();
                    Thread.sleep(10);
                }
            } catch (Throwable e) {
                Logger.error("World importer worker failed, finishing import early", e);
            } finally {
                this.onWorkerFinished();
            }
        });
        this.worker.setName("World importer");
    }

    private void onWorkerFinished() {
        this.isRunning = false;
        //If shutdown() already claimed the flag it is joining this thread and releases everything itself
        if (!this.isShutdown.getAndSet(true)) {
            this.releaseResources();
        }
        this.closeZip();
        this.worker = null;
        var callback = this.completionCallback;
        if (callback != null) {
            callback.onCompletion(this.totalChunks.get());
        }
    }

    public boolean isBusy() {
        return this.isRunning || this.worker != null;
    }

    public boolean isRunning() {
        return this.isRunning || (this.worker != null && this.worker.isAlive());
    }

    private void importRegionFile(File file) throws IOException {
        var name = file.getName();
        var sections = name.split("\\.");
        if (sections.length != 4 || (!sections[0].equals("r")) || (!sections[3].equals("mca"))) {
            Logger.error("Unknown file: " + name);
            throw new IllegalStateException();
        }
        int rx = 0;
        int rz = 0;
        try {
            rx = Integer.parseInt(sections[1]);
            rz = Integer.parseInt(sections[2]);
        } catch (NumberFormatException e) {
            Logger.error("Invalid format for region position, x: \""+sections[1]+"\" z: \"" + sections[2] + "\" skipping region");
            return;
        }
        try (var fileStream = FileChannel.open(file.toPath(), StandardOpenOption.READ)) {
            if (fileStream.size() == 0 || fileStream.size() > MAX_REGION_BYTES) {
                return;
            }
            var fileData = new MemoryBuffer(fileStream.size());
            try {
                //1.47.6: read until full (one read() may return less, leaving the rest uninitialised native memory)
                var bb = fileData.asByteBuffer();
                while (bb.hasRemaining() && fileStream.read(bb, bb.position()) > 0) {
                }
                if (bb.position() < 8192) {
                    Logger.warn("Header of region file invalid");
                    return;
                }
                this.importRegion(fileData, rx, rz);
            } finally {
                fileData.free();
            }
        }
    }


    private void importRegion(MemoryBuffer regionFile, int x, int z) {
        //Find and load all saved chunks
        if (regionFile.size < 8192) {//File not big enough
            Logger.warn("Header of region file invalid");
            return;
        }
        for (int idx = 0; idx < 1024; idx++) {
            int sectorMeta = Integer.reverseBytes(MemoryUtil.memGetInt(regionFile.address+idx*4));//Assumes little endian
            if (sectorMeta == 0) {
                //Empty chunk
                continue;
            }
            int sectorStart = sectorMeta>>>8;
            int sectorCount = sectorMeta&((1<<8)-1);

            if (sectorCount == 0) {
                continue;
            }

            //TODO: create memory copy for each section
            if ((sectorStart + (long)sectorCount) * 4096L > regionFile.size) {
                Logger.warn("Cannot access chunk sector as it goes out of bounds. start bytes: " + (sectorStart*4096) + " sector count: " + sectorCount + " fileSize: " + regionFile.size);
                continue;
            }

            {
                long base = regionFile.address + sectorStart * 4096L;
                int chunkLen = sectorCount * 4096;
                int m = Integer.reverseBytes(MemoryUtil.memGetInt(base));
                byte b = MemoryUtil.memGetByte(base + 4L);
                if (m == 0) {
                    Logger.error("Chunk is allocated, but stream is missing");
                } else {
                    int n = m - 1;
                    if (sectorStart*4096L + 5L + n > regionFile.size) {
                        Logger.warn("Chunk stream to small");
                    } else if ((b & 128) != 0) {
                        if (n != 0) {
                            Logger.error("Chunk has both internal and external streams");
                        }
                        Logger.error("Chunk has external stream which is not supported");
                    } else if (n > chunkLen-5) {
                        Logger.error("Chunk stream is truncated: expected "+n+" but read " + (chunkLen-5));
                    } else if (n < 0) {
                        Logger.error("Declared size of chunk is negative");
                    } else {
                        var data = new MemoryBuffer(n).cpyFrom(base + 5);
                        this.jobQueue.add(()-> {
                            if (!this.isRunning) {
                                data.free();
                                return;
                            }
                            //Every path must account for the chunk, otherwise the worker waits forever for
                            // chunksProcessed to reach totalChunks
                            boolean processed = false;
                            try {
                                try (var decompressedData = this.decompress(b, data)) {
                                    if (decompressedData == null) {
                                        Logger.error("Error decompressing chunk data");
                                    } else {
                                        //1.47.4: a byte budget (NbtIo.read(DataInput) has none); 64 MiB leaves room for
                                        // modded chunks with large block entity data
                                        var nbt = NbtIo.read(decompressedData, new net.minecraft.nbt.NbtAccounter(64L << 20));
                                        processed = this.importChunkNBT(nbt, x, z);
                                    }
                                }
                            } catch (Exception e) {
                                Logger.error("Failed to read chunk in region (" + x + ", " + z + "), skipping", e);
                            } finally {
                                data.free();
                                if (processed) {
                                    this.updateCallback.onUpdate(this.chunksProcessed.incrementAndGet(), this.estimatedTotalChunks.get());
                                } else {
                                    //Not a real/importable chunk or failed to read, remove it from the total
                                    this.totalChunks.decrementAndGet();
                                }
                            }
                        });
                        this.totalChunks.incrementAndGet();
                        this.estimatedTotalChunks.incrementAndGet();
                        this.service.execute();
                    }
                }
            }
        }
    }

    private static InputStream createInputStream(MemoryBuffer data) {
        return new InputStream() {
            private long offset = 0;
            @Override
            public int read() {
                //End of a truncated/corrupt payload must be EOF, not a read past the native buffer (NbtIo would then
                // walk arbitrary memory: a hard JVM crash)
                if (this.offset >= data.size) {
                    return -1;
                }
                return MemoryUtil.memGetByte(data.address + (this.offset++)) & 0xFF;
            }

            @Override
            public int read(byte[] b, int off, int len) {
                if (len == 0) {
                    return 0;
                }
                len = Math.min(len, this.available());
                if (len <= 0) {
                    return -1;
                }
                UnsafeUtil.memcpy(data.address+this.offset, len, b, off); this.offset+=len;
                return len;
            }

            @Override
            public int available() {
                return (int) (data.size-this.offset);
            }
        };
    }

    private DataInputStream decompress(byte flags, MemoryBuffer stream) throws IOException {
        RegionFileVersion chunkStreamVersion = RegionFileVersion.fromId(flags);
        if (chunkStreamVersion == null) {
            Logger.error("Chunk has invalid chunk stream version");
            return null;
        } else {
            return new DataInputStream(chunkStreamVersion.wrap(createInputStream(stream)));
        }
    }

    //Returns true if the chunk counts as processed, false if it is not a real/importable chunk (caller does the accounting)
    private boolean importChunkNBT(CompoundTag chunk, int regionX, int regionZ) {
        if (!chunk.contains("Status")) {
            //Its not real so decrement the chunk
            return false;
        }

        //Dont process non full chunk sections
        var status = ChunkStatus.byName(chunk.getString("Status"));
        if (status != ChunkStatus.FULL && status != ChunkStatus.EMPTY) {//We also import empty since they are from data upgrade
            return false;
        }

        try {
            int x = chunk.getInt("xPos");
            int z = chunk.getInt("zPos");
            if (x>>5 != regionX || z>>5 != regionZ) {
                Logger.error("Chunk position is not located in correct region, expected: (" + regionX + ", " + regionZ+"), got: " + "(" + (x>>5) + ", " + (z>>5)+"), importing anyway");
            }

            int[] surfaceHeights = decodeSurfaceHeights(chunk);
            for (var sectionE : chunk.getList("sections", Tag.TAG_COMPOUND)) {
                var section = (CompoundTag) sectionE;
                int y = section.getInt("Y");
                this.importSectionNBT(x, y, z, section, surfaceHeights);
            }
        } catch (Exception e) {
            Logger.error("Exception importing world chunk:",e);
        }

        return true;
    }

    private static final byte[] EMPTY = new byte[0];
    private static final long MAX_REGION_BYTES = 256L << 20;//1.47.6: a region file (1024 chunks) larger than this is skipped
    private static final ThreadLocal<VoxelizedSection> SECTION_CACHE = ThreadLocal.withInitial(VoxelizedSection::createEmpty);
    private void importSectionNBT(int x, int y, int z, CompoundTag section, int[] surfaceHeights) {
        if (section.getCompound("block_states").isEmpty()) {
            return;
        }

        byte[] blockLightData = section.getByteArray("BlockLight");
        byte[] skyLightData = section.getByteArray("SkyLight");

        //1.47.6: DataLayer throws on any length but 2048; a bad array now drops that light instead of the section
        if (blockLightData.length != 0 && blockLightData.length != DataLayer.SIZE) blockLightData = new byte[0];
        if (skyLightData.length != 0 && skyLightData.length != DataLayer.SIZE) skyLightData = new byte[0];
        DataLayer blockLight;
        if (blockLightData.length != 0) {
            blockLight = new DataLayer(blockLightData);
        } else {
            blockLight = null;
        }

        DataLayer skyLight;
        if (skyLightData.length != 0) {
            skyLight = new DataLayer(skyLightData);
        } else {
            skyLight = null;
        }

        var blockStatesRes = blockStateCodec.parse(NbtOps.INSTANCE, section.getCompound("block_states"));
        //? if 1.20.1 {
        if (blockStatesRes.result().isEmpty()) {//1.47.6: the return in the old ifRight lambda only left the lambda
            return;
        }
        //?} else {
        /*if (!blockStatesRes.hasResultOrPartial()) {
            //TODO: if its only partial, it means should try to upgrade the nbt format with datafixerupper probably
            return;
        }
        *///?}
        var blockStates = blockStatesRes.getOrThrow(false, Logger::error);
        var biomes = this.defaultBiomeProvider;
        var optBiomes = section.getCompound("biomes");
        if (!optBiomes.isEmpty()) {
            biomes = this.biomeCodec.parse(NbtOps.INSTANCE, optBiomes).result().orElse(this.defaultBiomeProvider);
        }
        VoxelizedSection csec = WorldConversionFactory.convert(
                SECTION_CACHE.get().setPosition(x, y, z),
                this.world.getMapper(),
                blockStates,
                biomes,
                (bx, by, bz) -> {
                    int block = 0;
                    int sky = surfaceHeights != null && (y * 16 + by) >= surfaceHeights[bx | (bz << 4)] - 1 ? 15 : 0;
                    if (blockLight != null) {
                        block = blockLight.get(bx, by, bz);
                    }
                    if (skyLight != null) {
                        sky = skyLight.get(bx, by, bz);
                    }
                    return (byte) (sky|(block<<4));
                }
        );

        WorldVoxilizedSectionMipper.mipSection(csec, this.world.getMapper());
        WorldUpdater.insertUpdate(this.world, csec);
    }

    private int[] decodeSurfaceHeights(CompoundTag chunk) {
        long[] packed = chunk.getCompound("Heightmaps").getLongArray("WORLD_SURFACE");
        if (packed.length == 0) return null;
        int bits = this.heightmapBits;
        int perLong = 64 / bits;
        if (packed.length * perLong < 256) return null;
        long mask = (1L << bits) - 1L;
        int[] result = new int[256];
        for (int i = 0; i < result.length; i++) result[i] = this.minBuildHeight + (int) ((packed[i / perLong] >>> ((i % perLong) * bits)) & mask);
        return result;
    }
}
