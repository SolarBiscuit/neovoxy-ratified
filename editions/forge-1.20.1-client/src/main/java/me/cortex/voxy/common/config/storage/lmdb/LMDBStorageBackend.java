package me.cortex.voxy.common.config.storage.lmdb;

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.config.ConfigBuildCtx;
import me.cortex.voxy.common.config.storage.StorageBackend;
import me.cortex.voxy.common.config.storage.StorageConfig;
import me.cortex.voxy.common.util.MemoryBuffer;
import me.cortex.voxy.common.util.UnsafeUtil;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.lmdb.MDBVal;

import java.nio.ByteBuffer;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongConsumer;
import java.util.function.Supplier;

import static org.lwjgl.util.lmdb.LMDB.*;

public class LMDBStorageBackend extends StorageBackend {
    private static final long GROW_SIZE = 1<<25;//Grow by 33 mb each time

    private final AtomicInteger accessingCounts = new AtomicInteger();
    private final ReentrantLock resizeLock = new ReentrantLock();

    private final LMDBInterface dbi;
    private final LMDBInterface.Database sectionDatabase;
    private final LMDBInterface.Database idMappingDatabase;
    private volatile boolean closed;//1.47.6: no transaction starts after close(), which waits for running ones
    public LMDBStorageBackend(String file) {
        this.dbi = new LMDBInterface.Builder()
                .setMaxDbs(2)
                .open(file, 0)//MDB_NOLOCK (IF I DO THIS, must sync the db manually)// TODO: THIS
                .fetch();
        try {
            this.dbi.setMapSize(GROW_SIZE);
            this.sectionDatabase = this.dbi.createDb("world_sections");
            this.idMappingDatabase = this.dbi.createDb("id_mapping");
        } catch (RuntimeException e) {
            this.dbi.close();//1.47.6: the environment leaked when opening failed here
            throw e;
        }
    }

    private void growEnv() {
        long size = this.dbi.getMapSize() + GROW_SIZE;
        Logger.info("Growing DBI env size to: " + size + " bytes");
        this.dbi.setMapSize(size);
    }

    //TODO: try optimize this hellscape of spagetti locking
    private <T> T resizingTransaction(Supplier<T> transaction) {
        while (true) {
            try {
                return this.synchronizedTransaction(transaction);
            } catch (Throwable e) {
                if (e.getMessage() != null && e.getMessage().startsWith("Code: -30792")) {//MDB_MAP_FULL
                    if (this.resizeLock.tryLock()) {
                        try {
                            //We must wait until all the other transactions have finished before we can resize
                            while (this.accessingCounts.get() != 0) {
                                Thread.onSpinWait();
                            }

                            this.growEnv();
                        } finally {
                            this.resizeLock.unlock();//A failed resize must not leave every reader spinning
                        }
                    }
                } else {
                    throw e;
                }
            }
        }
    }

    private <T> T synchronizedTransaction(Supplier<T> transaction) {
        try {
            this.accessingCounts.getAndAdd(1);
            if (this.closed) {
                throw new IllegalStateException("LOD storage is closed");
            }
            //Check if its locked, if it is locked then need to release the access, wait till resize is finished then
            while (this.resizeLock.isLocked()) {
                this.accessingCounts.getAndAdd(-1);
                while (this.resizeLock.isLocked()) {
                    Thread.onSpinWait();
                }
                this.accessingCounts.getAndAdd(1);
            }
            return transaction.get();
        } finally {
            this.accessingCounts.getAndAdd(-1);
        }
    }

    @Override
    public void iteratePositions(int level, LongConsumer consumer) {
        throw new IllegalStateException("Not yet implemented");
    }

    //TODO: make batch get and updates
    @Override
    public MemoryBuffer getSectionData(long key, MemoryBuffer scratch) {
        return this.synchronizedTransaction(() -> this.sectionDatabase.transaction(MDB_RDONLY, transaction->{
            var buff = transaction.stack.malloc(8);
            buff.putLong(0, key);
            var bb = transaction.get(buff);
            if (bb == null) {
                return null;
            }
            //Check before copying: an oversized (corrupt) value would otherwise write past the scratch buffer
            if (bb.remaining() <= 0 || bb.remaining() > scratch.size) {
                throw new me.cortex.voxy.common.config.section.CorruptSectionDataException(
                        "Stored section value is " + bb.remaining() + " bytes (scratch " + scratch.size + ")");
            }
            UnsafeUtil.memcpy(MemoryUtil.memAddress(bb), scratch.address, bb.remaining());
            return scratch.subSize(bb.remaining());
        }));
    }

    //TODO: pad data to like some alignemnt so that when the section gets saved or updated
    // it can use the same allocation
    public void setSectionData(long key, MemoryBuffer data) {
        this.resizingTransaction(() -> this.sectionDatabase.transaction(transaction->{
            var keyBuff = transaction.stack.malloc(8);
            keyBuff.putLong(0, key);
            transaction.put(keyBuff, MemoryUtil.memByteBuffer(data.address, (int) data.size), 0);
            return null;
        }));
    }

    public void deleteSectionData(long key) {
        this.synchronizedTransaction(() -> this.sectionDatabase.transaction(transaction->{
            var keyBuff = transaction.stack.malloc(8);
            keyBuff.putLong(0, key);
            transaction.del(keyBuff);
            return null;
        }));
    }

    public synchronized void putIdMapping(int id, ByteBuffer data) {
        this.resizingTransaction(()->this.idMappingDatabase.transaction(transaction->{
            var keyBuff = transaction.stack.malloc(4);
            keyBuff.putInt(0, id);
            transaction.put(keyBuff, data, 0);
            return null;
        }));
    }

    public Int2ObjectOpenHashMap<byte[]> getIdMappingsData() {
        return this.synchronizedTransaction(() -> {
            Int2ObjectOpenHashMap<byte[]> mapping = new Int2ObjectOpenHashMap<>();
            this.idMappingDatabase.transaction(MDB_RDONLY, transaction -> {
                try (var cursor = transaction.createCursor()) {
                    var keyPtr = MDBVal.malloc(transaction.stack);
                    var valPtr = MDBVal.malloc(transaction.stack);
                    while (cursor.get(MDB_NEXT, keyPtr, valPtr) != MDB_NOTFOUND) {
                        //1.47.6: a corrupt entry (short key, oversized value) is skipped instead of misread
                        if (keyPtr.mv_size() < 4 || valPtr.mv_size() > (4 << 20)) {
                            Logger.error("Skipping a corrupt LMDB id mapping (key " + keyPtr.mv_size() + " bytes, value " + valPtr.mv_size() + " bytes)");
                            continue;
                        }
                        int keyVal = keyPtr.mv_data().getInt(0);
                        byte[] data = new byte[(int) valPtr.mv_size()];
                        Objects.requireNonNull(valPtr.mv_data()).get(data);
                        if (mapping.put(keyVal, data) != null) {
                            throw new IllegalStateException("Multiple mappings to same id");
                        }
                    }
                }
                return null;
            });
            return mapping;
        });
    }

    public void flush() {
        this.dbi.flush(true);
    }

    public void close() {
        if (this.closed) {
            return;
        }
        this.closed = true;
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (this.accessingCounts.get() > 0) {//running transactions finish before the environment goes
            if (System.nanoTime() > deadline) {
                Logger.error("LOD storage still in use after 5s of closing (" + this.accessingCounts.get() + " operations), leaving it open");
                return;
            }
            java.util.concurrent.locks.LockSupport.parkNanos(1_000_000L);
        }
        this.sectionDatabase.close();
        this.idMappingDatabase.close();
        this.dbi.close();
    }

    public static class Config extends StorageConfig {
        @Override
        public StorageBackend build(ConfigBuildCtx ctx) {
            return new LMDBStorageBackend(ctx.ensurePathExists(ctx.substituteString(ctx.resolvePath())));
        }

        public static String getConfigTypeName() {
            return "LMDB";
        }
    }
}
