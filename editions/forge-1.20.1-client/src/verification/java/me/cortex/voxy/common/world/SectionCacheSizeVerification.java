package me.cortex.voxy.common.world;

/** verifySectionCacheSize (1.47.4, M1): the idle section cache sizes from the heap and from section_cache_mb. */
public class SectionCacheSizeVerification {
    public static void main(String[] args) {
        long gb = 1L << 30;
        long[][] heap = {{2 * gb, 256}, {4 * gb, 256}, {8 * gb, 512}, {16 * gb, 1024}, {32 * gb, 2048}, {64 * gb, 2048}};
        for (long[] row : heap) {
            int got = WorldEngine.sectionCacheSizeForHeap(row[0]);
            check(got == row[1], (row[0] / gb) + " GB heap gives " + row[1] + " sections, got " + got);
        }
        int[][] mb = {{1, 64}, {16, 64}, {128, 512}, {512, 2048}, {2048, 8192}, {100000, 8192}};
        for (int[] row : mb) {
            int got = WorldEngine.sectionCacheSizeForMb(row[0]);
            check(got == row[1], row[0] + " MB gives " + row[1] + " sections, got " + got);
        }
        check(WorldEngine.sectionCacheSizeForMb(0) == WorldEngine.defaultSectionCacheSize(), "0 MB is automatic");
        check(WorldEngine.SECTION_BYTES == 256 * 1024, "a section is 256 KB");
        System.out.println("OK: heap and setting sizes (8 GB heap: " + WorldEngine.sectionCacheSizeForHeap(8 * gb) + " sections)");
    }

    private static void check(boolean ok, String what) {
        if (!ok) {
            System.out.println("FAILED: " + what);
            System.exit(1);
        }
    }
}
