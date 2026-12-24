package me.cortex.voxy.client;

import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongPredicate;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;

/**
 * 1.50.0 (NVX-020): sections of loaded chunks that were edited since the LODs last got them.
 * <p>
 * The LODs take a chunk when it unloads. Chunks can stay loaded beyond the render distance though (the extended chunk
 * request, or a server with a larger view distance), and what was built there was missing until they did unload. Their
 * chunks are ingested once vanilla no longer draws them: whole, like at an unload, as an edit changes the light above and
 * below it too. No Minecraft state in here: it runs in T0.
 */
final class EditedSections {
    /** Ticks a section that is already out of view waits, so a machine there costs one ingest per wait. */
    static final int FAR_DELAY = 100;

    //Section position -> the tick from which it may be ingested
    private final Long2LongOpenHashMap due = new Long2LongOpenHashMap();

    void edited(long section, long now, boolean outOfView) {
        this.due.putIfAbsent(section, outOfView ? now + FAR_DELAY : now);
    }

    /** Takes up to {@code max} chunks with sections that are out of view and due; forgets sections no longer loaded. */
    LongLinkedOpenHashSet take(long now, int max, LongPredicate loaded, LongPredicate outOfView) {
        var taken = new LongLinkedOpenHashSet();
        for (var it = this.due.long2LongEntrySet().fastIterator(); it.hasNext(); ) {
            var entry = it.next();
            long section = entry.getLongKey();
            if (!loaded.test(section)) {
                it.remove();//Ingested when its chunk unloaded
            } else if (entry.getLongValue() <= now && outOfView.test(section)) {
                long chunk = ChunkPos.asLong(SectionPos.x(section), SectionPos.z(section));
                if (taken.size() >= max && !taken.contains(chunk)) continue;
                it.remove();
                taken.add(chunk);
            }
        }
        return taken;
    }

    /**
     * Whether vanilla does not draw this section, from the camera's section. One section early, so the LOD is there
     * when vanilla lets go.
     */
    static boolean outOfView(long section, int cameraX, int cameraY, int cameraZ, int renderDistance) {
        long dx = SectionPos.x(section) - cameraX, dz = SectionPos.z(section) - cameraZ;
        int reach = Math.max(1, renderDistance - 1);
        return dx * dx + dz * dz >= (long) reach * reach || Math.abs(SectionPos.y(section) - cameraY) >= reach;
    }

    boolean isEmpty() {
        return this.due.isEmpty();
    }

    void clear() {
        this.due.clear();
        this.due.trim();
    }
}
