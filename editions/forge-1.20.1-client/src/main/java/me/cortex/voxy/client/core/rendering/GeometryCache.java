package me.cortex.voxy.client.core.rendering;

import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import me.cortex.voxy.client.core.rendering.building.BuiltSection;

import java.util.concurrent.locks.ReentrantLock;

//CPU side cache for section geometry, not thread safe
public class GeometryCache {
    private final ReentrantLock lock = new ReentrantLock();
    private long maxCombinedSize;
    private long currentSize;
    private final Long2ObjectLinkedOpenHashMap<BuiltSection> cache = new Long2ObjectLinkedOpenHashMap<>();
    public GeometryCache(long maxSize) {
        this.setMaxTotalSize(maxSize);
    }

    public void setMaxTotalSize(long size) {
        this.maxCombinedSize = size;
    }

    //Puts the section into the cache
    public void put(BuiltSection section) {
        BuiltSection prev;
        //1.48.0 (M8): unlocked in finally (a throw here blocked every later mesh), and the entry just added always stays: a
        // mesh as large as the cache evicted itself and handed its freed buffer on
        this.lock.lock();
        try {
            prev = this.cache.putAndMoveToLast(section.position, section);
            this.currentSize += section.geometryBuffer.size;
            if (prev != null) {
                this.currentSize -= prev.geometryBuffer.size;
            }
            while (this.maxCombinedSize <= this.currentSize && this.cache.size() > 1) {
                var entry = this.cache.removeFirst();
                this.currentSize -= entry.geometryBuffer.size;
                entry.free();
            }
        } finally {
            this.lock.unlock();
        }
        if (prev != null) {
            prev.free();
        }
    }

    public BuiltSection remove(long position) {
        this.lock.lock();
        try {
            var section = this.cache.remove(position);
            if (section != null) {
                this.currentSize -= section.geometryBuffer.size;
            }
            return section;
        } finally {
            this.lock.unlock();
        }
    }

    public void clear(long position) {
        var sec = this.remove(position);
        if (sec != null) {
            sec.free();
        }
    }

    public void free() {
        this.lock.lock();
        try {
            this.cache.values().forEach(BuiltSection::free);
        } finally {
            this.cache.clear();
            this.currentSize = 0;
            this.lock.unlock();
        }
    }
}
