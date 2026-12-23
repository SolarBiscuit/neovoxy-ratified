package me.cortex.voxy.commonImpl.importers;

import me.cortex.voxy.common.util.BitMath;
import me.cortex.voxy.common.world.other.Mapper;

import java.io.DataInputStream;
import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;

/**
 * Decodes the payloads of a Distant Horizons database. Pure: no registries, natives or logging, so verifyImporterFuzz can
 * feed it corrupt data (1.47.8, split out of DHImporter unchanged). Bad data throws IOException or a RuntimeException.
 */
final class DhDataParser {
    private static final VarHandle LONG = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.BIG_ENDIAN);
    private static final String BLOCK_STATE_SEPARATOR = "_DH-BSW_";
    private static final String STATE_SEPARATOR = "_STATE_";
    private static final int MAX_MAPPINGS = 1 << 20;
    private static final int Y_MASK = 0b11111111_00_1111_0000_0000;

    /** One mapping entry; {@code block} is null for air, {@code state} is null when the entry names no properties. */
    record MappingEntry(String biome, String block, String state) {}

    private DhDataParser() {}

    static int readMappingCount(DataInputStream stream) throws IOException {
        int entries = stream.readInt();
        if (entries < 0 || entries > MAX_MAPPINGS) {//1.47.6: a corrupt count allocated up to 16 GB
            throw new IllegalStateException("Bad DH mapping entry count " + entries);
        }
        return entries;
    }

    static MappingEntry splitMapping(String entry) {
        int idx = entry.indexOf(BLOCK_STATE_SEPARATOR);
        if (idx == -1) {
            throw new IllegalStateException("Bad DH mapping entry");
        }
        String biome = entry.substring(0, idx);
        String rest = entry.substring(idx + BLOCK_STATE_SEPARATOR.length());
        if (rest.equals("AIR")) {
            return new MappingEntry(biome, null, null);
        }
        int stateIdx = rest.indexOf(STATE_SEPARATOR);
        return stateIdx == -1 ? new MappingEntry(biome, rest, null)
                : new MappingEntry(biome, rest.substring(0, stateIdx), rest.substring(stateIdx + STATE_SEPARATOR.length()));
    }

    /** Reads the 64 columns of one x row into {@code storage} (16 blocks of x, 64 of z, {@code maxY} high). */
    static void readRow(DataInputStream stream, byte[] col, long[] storage, long[] mapping, int x, int maxY) throws IOException {
        for (int z = 0; z < 64; z++) {
            int bPos = BitMath.expand(x & 0xF, 0b00_00_0000_0000_1111) | BitMath.expand(z, 0b00_11_0000_1111_0000);
            short cl = stream.readShort();
            if (cl < 0 || cl * 8 > col.length) {//1.47.6: a column has at most a run per block of height; more overran col
                throw new IllegalStateException("Bad DH column length " + cl);
            }
            stream.readFully(col, 0, cl * 8);//a short read left stale entries
            for (int j = 0; j < cl; j++) {
                long entry = (long) LONG.get(col, j * 8);
                int id = getId(entry);
                if (id >= mapping.length) {
                    throw new IllegalStateException("DH column names mapping " + id + " of " + mapping.length);
                }
                long mEntry = Mapper.withLight(mapping[id], (getBlockLight(entry) << 4) | getSkyLight(entry));
                int startY = getMinHeight(entry);
                //DH data from a taller world: skip runs outside this world (they wrapped the masked loop and
                // indexed past the storage array)
                if (startY >= maxY) continue;
                int endY = Math.min(startY + getHeight(entry), maxY);
                if (endY <= startY) continue;
                //Insert all entries into data cache
                startY = BitMath.expand(startY, Y_MASK);
                endY = BitMath.expand(endY, Y_MASK);
                final int step = (~Y_MASK) + 1;
                for (int y = startY; y != endY; y = (y + step) & Y_MASK) {
                    storage[y + bPos] = mEntry;
                }
            }
        }
    }

    private static int getId(long dp) {
        return (int) (dp & Integer.MAX_VALUE);
    }

    private static int getHeight(long dp) {
        return (int) ((dp >>> 32) & ((1 << 12) - 1));
    }

    private static int getMinHeight(long dp) {
        return (int) ((dp >>> (32 + 12)) & ((1 << 12) - 1));
    }

    private static int getSkyLight(long dp) {
        return (int) ((dp >>> (32 + 12 + 12)) & 0xF);
    }

    private static int getBlockLight(long dp) {
        return (int) ((dp >>> (32 + 12 + 12 + 4)) & 0xF);
    }
}
