package me.cortex.voxy.commonImpl.importers;

import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.thread.Service;
import me.cortex.voxy.common.thread.ServiceManager;
import me.cortex.voxy.common.util.ByteBufferBackedInputStream;
import me.cortex.voxy.common.util.Pair;
import me.cortex.voxy.common.voxelization.VoxelizedSection;
import me.cortex.voxy.common.voxelization.WorldConversionFactory;
import me.cortex.voxy.common.voxelization.WorldVoxilizedSectionMipper;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldUpdater;
import me.cortex.voxy.common.world.other.Mapper;
import me.cortex.voxy.commonImpl.importers.IDataImporter.ICompletionCallback;
import me.cortex.voxy.commonImpl.importers.IDataImporter.IUpdateCallback;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.apache.commons.io.IOUtils;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.zstd.Zstd;
import org.tukaani.xz.BasicArrayCache;
import org.tukaani.xz.ResettableArrayCache;
import org.tukaani.xz.XZInputStream;

import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.Channels;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

public class DHImporter implements IDataImporter {
    private final Connection db;
    private final WorldEngine engine;
    private final Service service;
    private final Level world;
    private final int bottomOfWorld;
    private final int worldHeightSections;
    private final Holder.Reference<Biome> defaultBiome;
    private final Registry<Biome> biomeRegistry;
    private final Registry<Block> blockRegistry;
    private volatile Thread runner;
    private volatile boolean isRunning = false;
    private final AtomicBoolean isShutdown = new AtomicBoolean();
    private final AtomicBoolean holdsEngineRef = new AtomicBoolean();
    private final AtomicInteger processedChunks = new AtomicInteger();
    private int totalChunks;
    private IUpdateCallback updateCallback;

    private record Task(int x, int z, int fmt, int compression) {
        public long distanceFromZero() {
            return ((long)this.x)*this.x+((long)this.z)*this.z;
        }
    }
    private final ConcurrentLinkedDeque<Task> tasks = new ConcurrentLinkedDeque<>();
    private static final class WorkCTX {
        private final PreparedStatement stmt;
        private final ResettableArrayCache cache;
        private final long[] storageCache;
        private final byte[] colScratch;
        private final VoxelizedSection section;

        private ByteBuffer zstdScratch;
        private ByteBuffer zstdScratch2;
        private final long zstdDCtx;

        public WorkCTX(PreparedStatement stmt, int worldHeight) {
            this.stmt = stmt;
            this.cache = new ResettableArrayCache(new BasicArrayCache());
            this.storageCache = new long[64*16*worldHeight];
            this.colScratch = new byte[1<<16];
            this.section = VoxelizedSection.createEmpty();
            this.zstdDCtx = Zstd.ZSTD_createDCtx();
        }

        public void free() {
            if (this.zstdScratch != null) {
                MemoryUtil.memFree(this.zstdScratch);
                MemoryUtil.memFree(this.zstdScratch2);
                this.zstdScratch = null;
                this.zstdScratch2 = null;
            }
            //The context is always created, so it must always be freed (XZ only imports never allocate scratch)
            Zstd.ZSTD_freeDCtx(this.zstdDCtx);
        }
    }

    public DHImporter(File file, WorldEngine worldEngine, Level mcWorld, ServiceManager servicePool, BooleanSupplier rateLimiter) {
        this.engine = worldEngine;
        this.world = mcWorld;
        this.biomeRegistry = mcWorld.registryAccess().registryOrThrow(Registries.BIOME);
        this.defaultBiome = this.biomeRegistry.getHolder(Biomes.PLAINS).orElseThrow();
        this.blockRegistry = mcWorld.registryAccess().registryOrThrow(Registries.BLOCK);

        this.bottomOfWorld = mcWorld.getMinBuildHeight();
        int worldHeight = mcWorld.getHeight();
        this.worldHeightSections = (worldHeight+15)/16;

        String con = "jdbc:sqlite:" + file.getPath();
        this.db = openDatabase(con);
        this.service = servicePool.createService(()->{
            try {
                var dataFetchStmt = this.db.prepareStatement("SELECT Data,ColumnGenerationStep,Mapping FROM FullData WHERE DetailLevel = 0 AND PosX = ? AND PosZ = ?;");
                var ctx = new WorkCTX(dataFetchStmt, this.worldHeightSections*16);
                return new Pair<>(()->{
                    this.importSection(dataFetchStmt, ctx, this.tasks.poll());
                },()->{
                    ctx.free();
                    try {
                        dataFetchStmt.close();
                    } catch (SQLException e) {
                        throw new RuntimeException(e);
                    }
                });
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        }, 10, "DH Importer", rateLimiter);
    }

    public void runImport(IUpdateCallback updateCallback, ICompletionCallback completionCallback) {
        if (this.isRunning()) {
            throw new IllegalStateException();
        }
        this.engine.acquireRef();
        this.holdsEngineRef.set(true);
        this.updateCallback = updateCallback;
        this.runner = new Thread(()-> {
            try {
                Queue<Task> taskQ = new PriorityQueue<>(Comparator.comparingLong(Task::distanceFromZero));
                try (var stmt = this.db.createStatement()) {
                    var resSet = stmt.executeQuery("SELECT PosX,PosZ,CompressionMode,DataFormatVersion FROM FullData WHERE DetailLevel = 0;");
                    while (resSet.next()) {
                        int x = resSet.getInt(1);
                        int z = resSet.getInt(2);
                        int compression = resSet.getInt(3);
                        int format = resSet.getInt(4);
                        if (format != 1) {
                            Logger.warn("Unknown format mode: " + format);
                            continue;
                        }
                        if (compression != 3 && compression != 4) {
                            Logger.warn("Unknown compression mode: " + compression);
                            continue;
                        }
                        taskQ.add(new Task(x, z, format, compression));
                    }
                    resSet.close();

                } catch (SQLException e) {
                    throw new RuntimeException(e);
                }

                this.totalChunks = taskQ.size() * (4*4);//(since there are 4*4 chunks to every dh section)

                while (this.isRunning&&!taskQ.isEmpty()) {
                    this.tasks.add(taskQ.poll());
                    this.service.execute();

                    while (this.tasks.size() > 100 && this.isRunning) {
                        try {
                            Thread.sleep(500);
                        } catch (InterruptedException e) {
                            throw new RuntimeException(e);
                        }
                    }
                }

                while (!this.tasks.isEmpty() && this.isRunning && this.service.isLive()) {//1.47.6: not forever on a dead service
                    try {
                        Thread.sleep(500);
                    } catch (InterruptedException e) {
                        throw new RuntimeException(e);
                    }
                }
            } catch (Throwable e) {
                Logger.error("DH importer failed, finishing import early", e);
            } finally {
                try {
                    completionCallback.onCompletion(this.processedChunks.get());
                } finally {
                    this.shutdown();
                }
            }
        });
        this.isRunning = true;
        this.runner.setDaemon(true);
        this.runner.start();
    }

    //1.47.6: read-only, so an import never writes to the Distant Horizons database. Falls back to read-write (as before)
    // where SQLite cannot open it read-only, e.g. a WAL database in a folder without its -shm file
    private static Connection openDatabase(String con) {
        var readOnly = new org.sqlite.SQLiteConfig();
        readOnly.setReadOnly(true);
        try {
            return DriverManager.getConnection(con, readOnly.toProperties());
        } catch (SQLException e) {
            Logger.warn("Could not open the DH database read-only (" + e.getMessage() + "), opening it read-write");
        }
        try {
            return DriverManager.getConnection(con);
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
    }

    private static String getSerialBlockState(BlockState state) {
        var props = new ArrayList<>(state.getProperties());
        props.sort((a, b) -> a.getName().compareTo(b.getName()));
        StringBuilder b = new StringBuilder();
        for (var prop : props) {
            String val = "NULL";
            if (state.hasProperty(prop)) {
                val = state.getValue(prop).toString();
            }
            b.append("{").append(prop.getName()).append(":").append(val).append("}");
        }
        return b.toString();
    }

    //TODO: add global mapping cache (with thread local secondary cache)
    private long[] readMappings(InputStream in, WorkCTX ctx) throws IOException {
        final String BLOCK_STATE_SEPARATOR_STRING = "_DH-BSW_";
        final String STATE_STRING_SEPARATOR = "_STATE_";
        var stream = new DataInputStream(in);
        int entries = stream.readInt();
        if (entries < 0 || entries > (1 << 20))//1.47.6: a corrupt count allocated up to 16 GB
            throw new IllegalStateException("Bad DH mapping entry count " + entries);
        long[] out = new long[entries];
        for (int i = 0; i < entries; i++) {
            int biomeId;
            int blockId;
            String encEntry = stream.readUTF();
            int idx = encEntry.indexOf(BLOCK_STATE_SEPARATOR_STRING);
            if (idx == -1)
                throw new IllegalStateException();
            {
                var biomeRes = ResourceLocation.tryParse(encEntry.substring(0, idx));
                var biome = this.biomeRegistry.
                //? if 1.20.1 {
                getOptional(biomeRes).orElse(this.defaultBiome.value());
                biomeId = this.engine.getMapper().getIdForBiome(this.biomeRegistry.wrapAsHolder(biome));
                //?} else {
                /*getHolder(biomeRes).orElse(this.defaultBiome);
                biomeId = this.engine.getMapper().getIdForBiome(biome);
                *///?}

            }
            {
                int b = idx + BLOCK_STATE_SEPARATOR_STRING.length();
                if (encEntry.substring(b).equals("AIR")) {
                    blockId = 0;
                } else {
                    var sIdx = encEntry.indexOf(STATE_STRING_SEPARATOR, b);
                    String bStateStr = null;
                    if (sIdx != -1) {
                        bStateStr = encEntry.substring(sIdx + STATE_STRING_SEPARATOR.length());
                    }
                    var bId = ResourceLocation.tryParse(encEntry.substring(b, sIdx != -1 ? sIdx : encEntry.length()));
                    var maybeBlock = this.blockRegistry.getOptional(bId);
                    Block block = Blocks.AIR;
                    if (maybeBlock.isPresent()) {
                        block = maybeBlock.get();
                    }
                    var state = block.defaultBlockState();
                    if (bStateStr != null && block != Blocks.AIR) {
                        boolean found = false;
                        for (BlockState bState : block.getStateDefinition().getPossibleStates()) {
                            if (getSerialBlockState(bState).equals(bStateStr)) {
                                state = bState;
                                found = true;
                                break;
                            }
                        }
                        if (!found) {
                            Logger.warn("Could not find block state with data", encEntry.substring(b));
                        }
                    }
                    if (block  == Blocks.AIR) {
                        Logger.warn("Could not find block entry with id:", bId);
                    }
                    blockId = this.engine.getMapper().getIdForBlockState(state);
                }
            }
            out[i] = Mapper.composeMappingId((byte) 0, blockId, biomeId);
        }
        stream.close();
        return out;
    }

    private static int getId(long dp) {
        return (int)(dp&Integer.MAX_VALUE);
    }

    private static int getHeight(long dp) {
        return (int)((dp>>>32)&((1<<12)-1));
    }

    private static int getMinHeight(long dp) {
        return (int)((dp>>>(32+12))&((1<<12)-1));
    }

    private static int getSkyLight(long dp) {
        return (int)((dp>>>(32+12+12))&0xF);
    }

    private static int getBlockLight(long dp) {
        return (int)((dp>>>(32+12+12+4))&0xF);
    }

    private static InputStream createDecompressedStream(int decompressor, InputStream in, WorkCTX ctx) throws IOException {
        if (decompressor == 3) {
            ctx.cache.reset();
            return new XZInputStream(IOUtils.toBufferedInputStream(in), 64 * 1024, false, ctx.cache);//1.47.6: 64 MiB limit (KiB), was none
        } else if (decompressor == 4) {
            if (ctx.zstdScratch == null) {
                ctx.zstdScratch = MemoryUtil.memAlloc(8196);
                ctx.zstdScratch2 = MemoryUtil.memAlloc(8196);
            }
            ctx.zstdScratch.clear();
            ctx.zstdScratch2.clear();
            try(var channel = Channels.newChannel(in)) {
                //Read the whole blob: IOUtils.read returns the bytes read (it fills the buffer), so the old
                // "== 0" loop stopped after the first 8 KB and larger columns failed to decompress
                while (true) {
                    if (!ctx.zstdScratch.hasRemaining()) {
                        var newBuffer = MemoryUtil.memAlloc(ctx.zstdScratch.capacity()*2);
                        ctx.zstdScratch.flip();
                        newBuffer.put(ctx.zstdScratch);
                        MemoryUtil.memFree(ctx.zstdScratch);
                        ctx.zstdScratch = newBuffer;
                    }
                    if (channel.read(ctx.zstdScratch) < 0) {
                        break;
                    }
                }
            }
            ctx.zstdScratch.limit(ctx.zstdScratch.position()).rewind();
            long contentSize = Zstd.ZSTD_getFrameContentSize(ctx.zstdScratch);
            if (contentSize > Integer.MAX_VALUE / 2) {
                throw new IllegalStateException("ZSTD frame too large: " + contentSize);
            }
            //Unknown (-1) or error (-2) content size: start from a guess and grow on dstSize_tooSmall
            int target = contentSize >= 0 ? (int) (contentSize * 1.1) + 16 : Math.max(8196, ctx.zstdScratch.remaining() * 8);
            long size;
            while (true) {
                if (ctx.zstdScratch2.capacity() < target) {
                    MemoryUtil.memFree(ctx.zstdScratch2);
                    ctx.zstdScratch2 = MemoryUtil.memAlloc(target);
                }
                ctx.zstdScratch2.clear();
                //LWJGL order is (dctx, dst, src): decompress the read blob (zstdScratch) into zstdScratch2
                size = Zstd.ZSTD_decompressDCtx(ctx.zstdDCtx, ctx.zstdScratch2, ctx.zstdScratch);
                if (!Zstd.ZSTD_isError(size) || contentSize >= 0 || target >= (1 << 28)) {
                    break;
                }
                target *= 2;
            }
            if (Zstd.ZSTD_isError(size)) {
                throw new IllegalStateException("ZSTD EXCEPTION: " + Zstd.ZSTD_getErrorName(size));
            }
            ctx.zstdScratch2.limit((int) size);
            return new ByteBufferBackedInputStream(ctx.zstdScratch2);
        } else {
            throw new IllegalArgumentException("Unknown compressor " + decompressor);
        }
    }

    //TODO: create VoxelizedSection of 32*32*32
    private void readColumnData(int X, int Z, InputStream in, WorkCTX ctx, long[] mapping) throws IOException {
        //TODO: add datacache betweein XZ input stream
        var stream = new DataInputStream(in);
        long[] storage = ctx.storageCache;
        VoxelizedSection section = ctx.section;
        byte[] col = ctx.colScratch;
        for (int x = 0; x < 64; x++) {
            for (int z = 0; z < 64; z++) {
                int bPos = me.cortex.voxy.common.util.BitMath.expand(x&0xF, 0b00_00_0000_0000_1111) |
                           me.cortex.voxy.common.util.BitMath.expand(z, 0b00_11_0000_1111_0000);
                short cl = stream.readShort();
                if (cl < 0 || cl * 8 > col.length) {//1.47.6: a column has at most a run per block of height; more overran col
                    throw new IllegalStateException("Bad DH column length " + cl);
                }
                stream.readFully(col, 0, cl*8);//a short read left stale entries
                for (int j = 0; j < cl; j++) {
                    long entry = (long) LONG.get(col, j*8);
                    long mEntry = Mapper.withLight(mapping[getId(entry)], (getBlockLight(entry) << 4) | getSkyLight(entry));
                    int startY = getMinHeight(entry);
                    int tall = getHeight(entry);
                    int maxY = this.worldHeightSections*16;
                    //DH data from a taller world: skip runs outside this world (they wrapped the masked loop and
                    // indexed past the storage array)
                    if (startY < 0 || startY >= maxY) continue;
                    int endY = Math.min(startY+tall, maxY);
                    if (endY <= startY) continue;
                    //if (endY < startY+tall && ((this.worldHeightSections*16)+1 != startY+tall)) {
                    //    int a = 0;
                    //}
                    //Insert all entries into data cache
                    startY = me.cortex.voxy.common.util.BitMath.expand(startY, 0b11111111_00_1111_0000_0000);
                    endY = me.cortex.voxy.common.util.BitMath.expand(endY, 0b11111111_00_1111_0000_0000);
                    final int Msk = 0b11111111_00_1111_0000_0000;
                    final int iMsk1 = (~Msk)+1;
                    for (int y = startY; y != endY; y = (y+iMsk1)&Msk) {
                        storage[y+bPos] = mEntry;
                        //touched[(idx >>> 12)>>6] |= 1L<<(idx&0x3f);
                    }
                }
            }

            if ((x+1)%16==0) {
                for (int sz = 0; sz < 4; sz++) {
                    for (int sy = 0; sy < this.worldHeightSections; sy++) {
                        {
                            int base = (sz|(sy<<2))<<12;
                            int nonAirCount = 0;
                            final var dat = section.section;
                            for (int i = 0; i < 4096; i++) {
                                nonAirCount += Mapper.isAir(dat[i] = storage[i+base])?0:1;
                            }
                            section.lvl0NonAirCount = nonAirCount;
                        }

                        WorldVoxilizedSectionMipper.mipSection(section, this.engine.getMapper());

                        section.setPosition(X*4+(x>>4), sy+(this.bottomOfWorld>>4), (Z*4)+sz);
                        WorldUpdater.insertUpdate(this.engine, section);
                    }

                    int count = this.processedChunks.incrementAndGet();
                    this.updateCallback.onUpdate(count, this.totalChunks);
                }
                Arrays.fill(storage, 0);
                //Process batch
            }
        }
        stream.close();
    }
    private void importSection(PreparedStatement dataFetchStmt, WorkCTX ctx, Task task) {
        if (!this.isRunning || task == null) {//1.47.6: the queue can be drained by shutdown
            return;
        }
        try {
            dataFetchStmt.setInt(1, task.x);
            dataFetchStmt.setInt(2, task.z);
            try (var rs = dataFetchStmt.executeQuery()) {
                if (!rs.next()) {//1.47.6: no row for this position
                    return;
                }
                var mapping = readMappings(createDecompressedStream(task.compression, rs.getBinaryStream(3), ctx), ctx);
                //var columnGenStep = new byte[64*64];
                //readStream(rs.getBinaryStream(2), cache, columnGenStep);
                readColumnData(task.x, task.z, createDecompressedStream(task.compression, rs.getBinaryStream(1), ctx), ctx, mapping);
            };
        } catch (SQLException | IOException e) {
            throw new RuntimeException(e);
        }
    }

    public void shutdown() {
        //Runner self-shutdown and cancelImport can race, only one of them may release everything
        if (this.isShutdown.getAndSet(true)) {
            return;
        }
        this.isRunning = false;
        while (!this.tasks.isEmpty())
            this.tasks.poll();
        var runner = this.runner;
        try {
            if (runner != null && runner != Thread.currentThread()) {
                runner.join();
            }
        } catch (InterruptedException e) {
            throw new RuntimeException(e);
        }
        if (this.service.isLive()) {
            this.service.shutdown();
        }
        if (this.holdsEngineRef.getAndSet(false)) {
            this.engine.releaseRef();
        }
        try {
            this.db.close();
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
        this.updateCallback = null;
        this.runner = null;
    }

    @Override
    public boolean isRunning() {
        return this.isRunning;
    }

    @Override
    public WorldEngine getEngine() {
        return this.engine;
    }

    private static VarHandle create(Class<?> viewArrayClass) {
        return MethodHandles.byteArrayViewVarHandle(viewArrayClass, ByteOrder.BIG_ENDIAN);
    }

    public static final boolean HasRequiredLibraries;

    private static final VarHandle LONG = create(long[].class);
    static {
        boolean hasJDBC = false;
        try {
            Class.forName("org.sqlite.JDBC");
            Class.forName("org.tukaani.xz.XZInputStream");
            hasJDBC = true;
        } catch (ClassNotFoundException | NoClassDefFoundError e) {
            //throw new RuntimeException(e);
            Logger.warn("Unable to load sqlite JDBC or lzma decompressor, DHImporting wont be available");
        }
        HasRequiredLibraries = hasJDBC;
    }

}
