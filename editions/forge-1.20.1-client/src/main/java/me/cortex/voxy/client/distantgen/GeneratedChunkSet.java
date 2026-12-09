package me.cortex.voxy.client.distantgen;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.world.level.ChunkPos;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * A set of chunk positions stored as one 32x32 bitmap per region, saved to a small binary file. Used for chunks
 * NeoVoxy chunk generation has turned into LODs and chunks the Xaero map writer has filled. Not thread-safe;
 * {@link #copy()} hands a snapshot to a save thread.
 */
public final class GeneratedChunkSet {
    private static final int MAGIC = 0x4E56444C;//NVDL
    // 2: version 1 files could hold chunks wrongly marked done (inside the server view distance, never ingested)
    private static final int VERSION = 2;
    private static final int WORDS = 32 * 32 / 64;

    private final Long2ObjectOpenHashMap<long[]> regions = new Long2ObjectOpenHashMap<>();
    private long count;

    public boolean contains(int cx, int cz) {
        long[] bits = this.regions.get(ChunkPos.asLong(cx >> 5, cz >> 5));
        if (bits == null) return false;
        int bit = ((cz & 31) << 5) | (cx & 31);
        return (bits[bit >>> 6] & (1L << bit)) != 0;
    }

    /** Returns true if the chunk was not already marked. */
    public boolean mark(int cx, int cz) {
        long[] bits = this.regions.computeIfAbsent(ChunkPos.asLong(cx >> 5, cz >> 5), k -> new long[WORDS]);
        int bit = ((cz & 31) << 5) | (cx & 31);
        long mask = 1L << bit;
        if ((bits[bit >>> 6] & mask) != 0) return false;
        bits[bit >>> 6] |= mask;
        this.count++;
        return true;
    }

    public long size() {
        return this.count;
    }

    public void clear() {
        this.regions.clear();
        this.count = 0;
    }

    public GeneratedChunkSet copy() {
        var copy = new GeneratedChunkSet();
        for (var entry : this.regions.long2ObjectEntrySet()) {
            copy.regions.put(entry.getLongKey(), entry.getValue().clone());
        }
        copy.count = this.count;
        return copy;
    }

    public void write(Path file) throws IOException {
        Files.createDirectories(file.getParent());
        //Unique temp name: never shared with another writer of the same file
        Path temporary = Files.createTempFile(file.getParent(), file.getFileName().toString(), ".tmp");
        try {
        try (var out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(temporary)))) {
            out.writeInt(MAGIC);
            out.writeInt(VERSION);
            out.writeInt(this.regions.size());
            for (Long2ObjectMap.Entry<long[]> entry : this.regions.long2ObjectEntrySet()) {
                out.writeLong(entry.getLongKey());
                for (long word : entry.getValue()) {
                    out.writeLong(word);
                }
            }
        }
        try {
            Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException e) {
            Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
        }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    public static GeneratedChunkSet read(Path file) throws IOException {
        var set = new GeneratedChunkSet();
        if (!Files.exists(file)) return set;
        try (var in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            if (in.readInt() != MAGIC) {
                throw new IOException("Unknown chunk progress format in " + file);
            }
            if (in.readInt() != VERSION) {
                return set;//Older format: start over
            }
            int regionCount = in.readInt();
            for (int i = 0; i < regionCount; i++) {
                long key = in.readLong();
                long[] bits = new long[WORDS];
                for (int w = 0; w < WORDS; w++) {
                    bits[w] = in.readLong();
                    set.count += Long.bitCount(bits[w]);
                }
                set.regions.put(key, bits);
            }
        }
        return set;
    }
}
