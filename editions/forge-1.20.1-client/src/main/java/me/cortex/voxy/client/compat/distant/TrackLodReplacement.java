package me.cortex.voxy.client.compat.distant;

import me.cortex.voxy.client.config.VoxyConfig;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import org.lwjgl.system.MemoryUtil;
import java.util.Collection;
import static org.lwjgl.opengl.GL45C.*;

/**
 * Hash table of block positions covered by distant Create track meshes, read by the LOD fragment shader (binding 2).
 * One persistent buffer: it only grows, is rewritten when the track set changes, and is bound with the used range so
 * the shader's replacedTracks.length() is the table size.
 */
public final class TrackLodReplacement {
    private static int buffer;
    private static long allocatedBytes;
    private static long usedBytes;
    private static boolean ready;
    private TrackLodReplacement() {}

    public static boolean isTrack(BlockState state) {
        for (Class<?> type = state.getBlock().getClass(); type != null; type = type.getSuperclass()) {
            if (type.getName().equals("com.simibubi.create.content.trains.track.TrackBlock")) return true;
        }
        return false;
    }

    public static void upload(Collection<BlockPos> blocks) {
        int capacity = 1;
        while (capacity < blocks.size() * 2) capacity <<= 1;
        long size = capacity * 16L;
        var data = MemoryUtil.memCalloc(capacity * 16);
        try {
            for (BlockPos p : blocks) {
                int slot = hash(p.getX(), p.getY(), p.getZ()) & (capacity - 1);
                while (data.getInt(slot * 16 + 12) != 0) slot = (slot + 1) & (capacity - 1);
                data.putInt(slot * 16, p.getX()).putInt(slot * 16 + 4, p.getY())
                        .putInt(slot * 16 + 8, p.getZ()).putInt(slot * 16 + 12, 1);
            }
            if (buffer == 0) {
                buffer = glCreateBuffers();
                allocatedBytes = 0;
            }
            if (size > allocatedBytes) {
                glNamedBufferData(buffer, data, GL_DYNAMIC_DRAW);
                allocatedBytes = size;
            } else {
                glNamedBufferSubData(buffer, 0, data);
            }
            usedBytes = size;
            ready = !blocks.isEmpty();
        } finally {
            MemoryUtil.memFree(data);
        }
    }

    private static int hash(int x, int y, int z) {
        return x * 73856093 ^ y * 19349663 ^ z * 83492791;
    }

    public static boolean enabled() { return ready && VoxyConfig.CONFIG.distantTracks; }
    public static void bind() {
        if (buffer == 0) upload(java.util.List.of());
        glBindBufferRange(GL_SHADER_STORAGE_BUFFER, 2, buffer, 0, usedBytes);
    }
    /** Disables the replacement; the buffer is kept for the next upload, so this never touches GL. */
    public static void clear() {
        ready = false;
    }
}
