package me.cortex.voxy.commonImpl.importers;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Walks the chunk table of a region file (.mca). Pure: no game, native or logging classes, so verifyImporterFuzz can feed
 * it corrupt files (1.47.8, split out of WorldImporter unchanged).
 */
final class RegionFileParser {
    static final int HEADER_BYTES = 8192;

    interface Visitor {
        /** A chunk stream that lies fully inside the file and its own sectors. */
        void chunk(byte version, int offset, int length);

        /** A table entry that is skipped. */
        void rejected(String reason);
    }

    private RegionFileParser() {}

    static void forEachChunk(ByteBuffer file, Visitor visitor) {
        var region = file.duplicate().order(ByteOrder.BIG_ENDIAN);
        long size = region.capacity();
        if (size < HEADER_BYTES) {
            visitor.rejected("Header of region file invalid");
            return;
        }
        for (int idx = 0; idx < 1024; idx++) {
            int sectorMeta = region.getInt(idx * 4);
            int sectorStart = sectorMeta >>> 8;
            int sectorCount = sectorMeta & 0xFF;
            if (sectorCount == 0) {
                continue;//Empty chunk
            }
            long base = sectorStart * 4096L;
            if (base + sectorCount * 4096L > size) {
                visitor.rejected("Cannot access chunk sector as it goes out of bounds. start bytes: " + base
                        + " sector count: " + sectorCount + " fileSize: " + size);
                continue;
            }
            int available = sectorCount * 4096 - 5;
            int declared = region.getInt((int) base);
            byte version = region.get((int) base + 4);
            int length = declared - 1;
            if (declared == 0) {
                visitor.rejected("Chunk is allocated, but stream is missing");
            } else if ((version & 128) != 0) {
                visitor.rejected(length != 0 ? "Chunk has both internal and external streams"
                        : "Chunk has external stream which is not supported");
            } else if (length < 0) {
                visitor.rejected("Declared size of chunk is negative");
            } else if (length > available) {
                visitor.rejected("Chunk stream is truncated: expected " + length + " but read " + available);
            } else {
                visitor.chunk(version, (int) base + 5, length);
            }
        }
    }
}
