package me.cortex.voxy.common.config.storage.rocksdb;

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import me.cortex.voxy.common.config.ConfigBuildCtx;
import me.cortex.voxy.common.config.storage.StorageBackend;
import me.cortex.voxy.common.config.storage.StorageConfig;
import me.cortex.voxy.common.util.MemoryBuffer;
import me.cortex.voxy.common.world.WorldEngine;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.rocksdb.*;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.LongConsumer;

public class RocksDBStorageBackend extends StorageBackend {
    private final RocksDB db;
    private final ColumnFamilyHandle worldSections;
    private final ColumnFamilyHandle idMappings;
    private final ReadOptions sectionReadOps;
    private final WriteOptions sectionWriteOps;

    //NOTE: closes in order, after the column family handles and the DB itself
    private final List<AbstractImmutableNativeReference> closeList = new ArrayList<>();
    private final List<ColumnFamilyHandle> handles = new ArrayList<>();
    private volatile boolean closed;

    public RocksDBStorageBackend(String path) {
        /*
        var lockPath = new File(path).toPath().resolve("LOCK");
        if (Files.exists(lockPath)) {
            System.err.println("WARNING, deleting rocksdb LOCK file");
            int attempts = 10;
            while (attempts-- != 0) {
                try {
                    Files.delete(lockPath);
                    break;
                } catch (IOException e) {
                    try {
                        Thread.sleep(1000);
                    } catch (InterruptedException ex) {
                        throw new RuntimeException(ex);
                    }
                }
            }
            if (Files.exists(lockPath)) {
                throw new RuntimeException("Unable to delete rocksdb lock file");
            }
        }
         */
        RocksDBNatives.load();

        //TODO: FIXME: DONT USE THE SAME options PER COLUMN FAMILY
        final ColumnFamilyOptions cfOpts = new ColumnFamilyOptions()
                .setCompressionType(CompressionType.ZSTD_COMPRESSION)
                .optimizeForSmallDb();

        final ColumnFamilyOptions cfWorldSecOpts = new ColumnFamilyOptions()
                .setCompressionType(CompressionType.NO_COMPRESSION)
                .setCompactionPriority(CompactionPriority.MinOverlappingRatio)
                .setLevelCompactionDynamicLevelBytes(true)
                .optimizeForPointLookup(128);

        var bCache = new HyperClockCache(128*1024L*1024L,0, 4, false);
        var filter = new BloomFilter(10);
        cfWorldSecOpts.setTableFormatConfig(new BlockBasedTableConfig()
                .setCacheIndexAndFilterBlocksWithHighPriority(true)
                .setBlockCache(bCache)
                .setDataBlockHashTableUtilRatio(0.75)
                //.setIndexType(IndexType.kHashSearch)//Maybe?
                .setDataBlockIndexType(DataBlockIndexType.kDataBlockBinaryAndHash)
                .setFilterPolicy(filter)
        );

        final List<ColumnFamilyDescriptor> cfDescriptors = Arrays.asList(
            new ColumnFamilyDescriptor(RocksDB.DEFAULT_COLUMN_FAMILY, cfOpts),
            new ColumnFamilyDescriptor("world_sections".getBytes(), cfWorldSecOpts),
            new ColumnFamilyDescriptor("id_mappings".getBytes(), cfOpts)
        );

        final DBOptions options = new DBOptions()
                //.setUnorderedWrite(true)
                .setAvoidUnnecessaryBlockingIO(true)
                .setIncreaseParallelism(2)
                .setCreateIfMissing(true)
                .setCreateMissingColumnFamilies(true)
                .setMaxTotalWalSize(1024*1024*128);//128 mb max WAL size

        List<ColumnFamilyHandle> handles = new ArrayList<>();
        //Everything native created so far, closed in order if opening fails (else the DB and its LOCK stay held until
        // restart and every retry fails); after success closeList takes them over
        List<AbstractImmutableNativeReference> created = new ArrayList<>(List.of(options, cfOpts, cfWorldSecOpts, filter, bCache));
        RocksDB db = null;
        try {
            db = RocksDB.open(options,
                    path, cfDescriptors,
                    handles);

            this.sectionReadOps = new ReadOptions();
            created.add(this.sectionReadOps);
            this.sectionWriteOps = new WriteOptions();
            created.add(this.sectionWriteOps);

            this.worldSections = handles.get(1);
            this.idMappings = handles.get(2);

            db.flushWal(true);
            this.db = db;
        } catch (Throwable e) {
            for (var handle : handles) {
                try { handle.close(); } catch (Throwable ignored) {}
            }
            if (db != null) {
                try { db.closeE(); } catch (Throwable ignored) {}
            }
            for (var ref : created) {
                try { ref.close(); } catch (Throwable ignored) {}
            }
            String message = e.getMessage() == null ? "" : e.getMessage();
            if (message.contains("lock") || message.contains("LOCK")) {
                throw new RuntimeException("The LOD database at " + path + " is in use by another Minecraft instance (or a"
                        + " previous session did not close it); close the other instance and rejoin", e);
            }
            throw e instanceof RuntimeException re ? re : new RuntimeException(e);
        }
        //Close order (RocksJava): column family handles, then the DB (see close()), then options/cache/filter
        this.handles.addAll(handles);
        this.closeList.add(this.sectionReadOps);
        this.closeList.add(this.sectionWriteOps);
        this.closeList.add(options);
        this.closeList.add(cfOpts);
        this.closeList.add(cfWorldSecOpts);
        this.closeList.add(filter);
        this.closeList.add(bCache);
    }

    @Override
    public void iteratePositions(int level, LongConsumer consumer) {
        this.enter();
        try {
            try (var stack = MemoryStack.stackPush()) {
                try (var iter = this.db.newIterator(this.worldSections, this.sectionReadOps)) {
                    ByteBuffer keyBuff = stack.calloc(8);
                    long keyBuffPtr = MemoryUtil.memAddress(keyBuff);
                    //TODO: this can be optimized if needed by useing a prefix-seek https://github.com/facebook/rocksdb/wiki/Prefix-Seek
    
                    if (level != -1) {//-1 means iterate all
                        var seekBuff = stack.calloc(8);
                        MemoryUtil.memPutLong(MemoryUtil.memAddress(seekBuff), Long.reverseBytes(Integer.toUnsignedLong(level) << 60));
                        iter.seek(seekBuff);//we seak to the first level
                    } else {
                        iter.seekToFirst();
                    }
                    while (iter.isValid() && !this.closed) {
                        keyBuff.clear();
                        iter.key(keyBuff);
                        long key = Long.reverseBytes(MemoryUtil.memGetLong(keyBuffPtr));
                        if (level != -1 && WorldEngine.getLevel(key) != level) {
                            break;
                        }
                        consumer.accept(key);
                        iter.next();
                    }
                }
            }
            } finally {
            this.exit();
        }
    }

    @Override
    public MemoryBuffer getSectionData(long key, MemoryBuffer scratch) {
        this.enter();
        try {
            try (var stack = MemoryStack.stackPush()){
                var buffer = stack.malloc(8);
                //HATE JAVA HATE JAVA HATE JAVA, Long.reverseBytes()
                //THIS WILL ONLY WORK ON LITTLE ENDIAN SYSTEM AAAAAAAAA ;-;
    
                MemoryUtil.memPutLong(MemoryUtil.memAddress(buffer), Long.reverseBytes(swizzlePos(key)));
    
                var result = this.db.get(this.worldSections,
                        this.sectionReadOps,
                        buffer,
                        MemoryUtil.memByteBuffer(scratch.address, (int) (scratch.size)));
    
                if (result == RocksDB.NOT_FOUND) {
                    return null;
                }
                //1.45.1: an empty value, or one larger than the scratch buffer (RocksDB returns the full size and copies
                // only what fits), is corrupt data. subSize threw IllegalArgumentException, which the section tracker
                // treats as an I/O failure, so that position could never load, mesh or ingest again
                if (result <= 0 || result > scratch.size) {
                    throw new me.cortex.voxy.common.config.section.CorruptSectionDataException(
                            "Stored section value of " + result + " bytes (buffer " + scratch.size + ")");
                }
    
                return scratch.subSize(result);
            } catch (RocksDBException e) {
                throw new RuntimeException(e);
            }
            } finally {
            this.exit();
        }
    }

    @Override
    public void setSectionData(long key, MemoryBuffer data) {
        this.enter();
        try {
            try (var stack = MemoryStack.stackPush()) {
                var keyBuff = stack.calloc(8);
                MemoryUtil.memPutLong(MemoryUtil.memAddress(keyBuff), Long.reverseBytes(swizzlePos(key)));
                this.db.put(this.worldSections, this.sectionWriteOps, keyBuff, data.asByteBuffer());
            } catch (RocksDBException e) {
                throw new RuntimeException(e);
            }
            } finally {
            this.exit();
        }
    }

    @Override
    public void deleteSectionData(long key) {
        this.enter();
        try {
            try {
                this.db.delete(this.worldSections, longToBytes(swizzlePos(key)));
            } catch (RocksDBException e) {
                throw new RuntimeException(e);
            }
            } finally {
            this.exit();
        }
    }

    @Override
    public void putIdMapping(int id, ByteBuffer data) {
        this.enter();
        try {
            try {
                var buffer = new byte[data.remaining()];
                data.get(buffer);
                data.rewind();
                this.db.put(this.idMappings, intToBytes(id), buffer);
            } catch (
                    RocksDBException e) {
                throw new RuntimeException(e);
            }
            } finally {
            this.exit();
        }
    }

    @Override
    public Int2ObjectOpenHashMap<byte[]> getIdMappingsData() {
        this.enter();
        try {
            var out = new Int2ObjectOpenHashMap<byte[]>();
            try (var iterator = this.db.newIterator(this.idMappings)) {
                for (iterator.seekToFirst(); iterator.isValid(); iterator.next()) {
                    out.put(bytesToInt(iterator.key()), iterator.value());
                }
            }
            return out;
            } finally {
            this.exit();
        }
    }

    @Override
    public void flush() {
        this.enter();
        try {
            try {
                this.db.flushWal(true);
            } catch (RocksDBException e) {
                throw new RuntimeException(e);
            }
            } finally {
            this.exit();
        }
    }

    //Operations in progress; close() waits for them. A forced shutdown (a ref still held after the timeout) used to
    // free the native DB and options under a running get/iterator: EXCEPTION_ACCESS_VIOLATION on exit
    private final java.util.concurrent.atomic.AtomicInteger inflight = new java.util.concurrent.atomic.AtomicInteger();

    private void enter() {
        this.inflight.incrementAndGet();
        if (this.closed) {
            this.inflight.decrementAndGet();
            throw new IllegalStateException("LOD storage is closed");
        }
    }

    private void exit() {
        this.inflight.decrementAndGet();
    }

    @Override
    public void close() {
        if (this.closed) {
            return;
        }
        this.closed = true;
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (this.inflight.get() > 0) {
            if (System.nanoTime() > deadline) {
                //Leaking the handles until exit is far better than freeing them under a running native call
                me.cortex.voxy.common.Logger.error("LOD storage still in use after 5s of closing (" + this.inflight.get() + " operations), leaving it open");
                return;
            }
            java.util.concurrent.locks.LockSupport.parkNanos(1_000_000L);
        }
        //Every step runs even if an earlier one fails (disk full on the WAL flush must not leave the DB and LOCK open)
        RuntimeException failure = null;
        try {
            this.db.flushWal(true);
        } catch (RocksDBException e) {
            failure = new RuntimeException(e);
        }
        //this.db.cancelAllBackgroundWork(true);//Rocksdb does this automatically (afak)
        for (var handle : this.handles) {
            try { handle.close(); } catch (Throwable ignored) {}
        }
        try {
            this.db.closeE();
        } catch (RocksDBException e) {
            if (failure == null) failure = new RuntimeException(e);
        }
        for (var ref : this.closeList) {
            try { ref.close(); } catch (Throwable ignored) {}
        }
        if (failure != null) {
            throw failure;
        }
    }

    private static byte[] intToBytes(int i) {
        return new byte[] {(byte)(i>>24), (byte)(i>>16), (byte)(i>>8), (byte) i};
    }
    private static int bytesToInt(byte[] i) {
        return (Byte.toUnsignedInt(i[0])<<24)|(Byte.toUnsignedInt(i[1])<<16)|(Byte.toUnsignedInt(i[2])<<8)|(Byte.toUnsignedInt(i[3]));
    }

    private static byte[] longToBytes(long l) {
        byte[] result = new byte[Long.BYTES];
        for (int i = Long.BYTES - 1; i >= 0; i--) {
            result[i] = (byte)(l & 0xFF);
            l >>= Byte.SIZE;
        }
        return result;
    }

    private static long bytesToLong(final byte[] b) {
        long result = 0;
        for (int i = 0; i < Long.BYTES; i++) {
            result <<= Byte.SIZE;
            result |= (b[i] & 0xFF);
        }
        return result;
    }

    public static class Config extends StorageConfig {
        @Override
        public StorageBackend build(ConfigBuildCtx ctx) {
            return new RocksDBStorageBackend(ctx.ensurePathExists(ctx.substituteString(ctx.resolvePath())));
        }

        public static String getConfigTypeName() {
            return "RocksDB";
        }
    }

    private static long swizzlePos(long key) {
        if (true) {
            return key;
        }
        if (WorldEngine.POS_FORMAT_VERSION != 1) throw new IllegalStateException("TODO: UPDATE THIS");
        return  (key&(0xFL<<60)) |
                me.cortex.voxy.common.util.BitMath.expand((key>>> 4)&((1L<<24)-1), 0b01010101010101010101010101010101_001001001001001001001001L) |
                me.cortex.voxy.common.util.BitMath.expand((key>>>52)&0xFF,         0b00000000000000000000000000000000_100100100100100100100100L) |
                me.cortex.voxy.common.util.BitMath.expand((key>>>28)&((1L<<24)-1), 0b10101010101010101010101010101010_010010010010010010010010L);
    }
}
