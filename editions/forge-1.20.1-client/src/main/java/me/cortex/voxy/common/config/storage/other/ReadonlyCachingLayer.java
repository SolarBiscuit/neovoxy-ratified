package me.cortex.voxy.common.config.storage.other;

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import me.cortex.voxy.common.config.ConfigBuildCtx;
import me.cortex.voxy.common.config.storage.StorageBackend;
import me.cortex.voxy.common.config.storage.StorageConfig;
import me.cortex.voxy.common.util.MemoryBuffer;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.function.LongConsumer;

public class ReadonlyCachingLayer extends StorageBackend {
    private final StorageBackend cache;
    private final StorageBackend onMiss;

    public ReadonlyCachingLayer(StorageBackend cache, StorageBackend onMiss) {
        this.cache = cache;
        this.onMiss = onMiss;
    }

    @Override
    public MemoryBuffer getSectionData(long key, MemoryBuffer scratch) {
        var result = this.cache.getSectionData(key, scratch);
        if (result != null) {
            return result;
        }
        result = this.onMiss.getSectionData(key, scratch);
        if (result != null) {
            //The result may live in a compressor's thread local scratch, which the cache's compressor (same class, same
            // scratch) writes to while reading it: store from a private copy
            var copy = result.copy();
            try {
                this.cache.setSectionData(key, copy);
            } finally {
                copy.free();
            }
        }
        return result;
    }

    @Override
    public void iteratePositions(int level , LongConsumer consumer) {
        throw new IllegalStateException("Not yet implemented");
    }

    @Override
    public void setSectionData(long key, MemoryBuffer data) {
        this.cache.setSectionData(key, data);
    }

    @Override
    public void deleteSectionData(long key) {
        this.cache.deleteSectionData(key);
    }

    @Override
    public void putIdMapping(int id, ByteBuffer data) {
        this.cache.putIdMapping(id, data);
    }

    @Override
    public Int2ObjectOpenHashMap<byte[]> getIdMappingsData() {
        //TODO: replicate this data onto the cache
        //New mappings are written to the cache (putIdMapping), so merge them over the onMiss mappings (cache wins)
        var mappings = new Int2ObjectOpenHashMap<>(this.onMiss.getIdMappingsData());
        mappings.putAll(this.cache.getIdMappingsData());
        return mappings;
    }

    @Override
    public void flush() {
        this.cache.flush();
        this.onMiss.flush();
    }

    @Override
    public void close() {
        this.cache.close();
        this.onMiss.close();
    }

    public static class Config extends StorageConfig {
        public StorageConfig cache;
        public StorageConfig onMiss;

        @Override
        public List<StorageConfig> getChildStorageConfigs() {
            return List.of(this.cache, this.onMiss);
        }

        @Override
        public StorageBackend build(ConfigBuildCtx ctx) {
            return new ReadonlyCachingLayer(this.cache.build(ctx), this.onMiss.build(ctx));
        }

        public static String getConfigTypeName() {
            return "ReadonlyCachingLayer";
        }
    }
}
