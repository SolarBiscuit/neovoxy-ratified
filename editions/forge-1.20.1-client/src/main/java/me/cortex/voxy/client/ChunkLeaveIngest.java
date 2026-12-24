package me.cortex.voxy.client;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.common.world.service.VoxelIngestService;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.chunk.LevelChunk;

/**
 * Ingests a client chunk when it leaves the client chunk cache, so blocks changed while it was loaded reach the LODs.
 * <p>
 * Changes inside a loaded chunk are not ingested live (but see ClientSectionReingest: removals on borders, and out of view), so
 * the copy taken when the chunk unloads is what the LOD keeps. That copy used to be taken in Sodium's
 * RenderSectionManager.onChunkRemoved, but Sodium (Xenon/Embeddium) queues that event in handleForgetLevelChunk after
 * vanilla's ClientChunkCache.drop has already cleared the chunk's slot, so the lookup found nothing and the chunk was
 * skipped: anything built or broken in a session stayed out of the LODs until those chunks were loaded again. A chunk
 * whose slot was overwritten by a newly loaded chunk (a teleport or fast flight moves the cache centre first) was lost
 * the same way. Here the chunk is ingested at the moment it leaves (drop, or the slot being overwritten, both of which
 * end in ClientLevel.unload) while its blocks and light are still there.
 * <p>
 * Positions ingested here are remembered until Sodium's onChunkRemoved for them, which then skips its own ingest (for
 * a chunk that lingered in its slot it would find the chunk and ingest it a second time). Client thread only.
 */
public final class ChunkLeaveIngest {
    private static final LongOpenHashSet INGESTED = new LongOpenHashSet();
    private static ClientLevel ingestedLevel;
    /** Chunk position ClientChunkCache.drop is dropping: drop ingests it itself, the ClientLevel.unload it calls not. */
    private static long dropping = Long.MIN_VALUE;

    private ChunkLeaveIngest() {
    }

    public static void beginDrop(long chunkPos) {
        dropping = chunkPos;
    }

    public static void endDrop() {
        dropping = Long.MIN_VALUE;
    }

    public static boolean isDropping(long chunkPos) {
        return dropping == chunkPos;
    }

    /** Ingests {@code chunk} (leaving the client cache) and remembers its position for {@link #consume}. */
    public static void ingestLeaving(ClientLevel level, LevelChunk chunk) {
        if (chunk == null || level == null || !VoxyConfig.CONFIG.ingestEnabled) return;
        if (VoxelIngestService.tryAutoIngestChunk(chunk)) {
            //A position Sodium never reports removed would stay forever; the set only saves duplicate work, so cap it
            if (ingestedLevel != level || INGESTED.size() > 65536) {
                INGESTED.clear();
                ingestedLevel = level;
            }
            INGESTED.add(chunk.getPos().toLong());
        }
    }

    public static void clear() {
        INGESTED.clear();
        ingestedLevel = null;
    }

    /** True (and forgotten) if the chunk at this position was already ingested when it left the cache. */
    public static boolean consume(ClientLevel level, long chunkPos) {
        if (ingestedLevel != level) return false;
        return INGESTED.remove(chunkPos);
    }
}
