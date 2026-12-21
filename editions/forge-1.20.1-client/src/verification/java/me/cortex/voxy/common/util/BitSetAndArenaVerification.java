package me.cortex.voxy.common.util;

/**
 * verifyBitSetAndArena (1.47.4): the node id bit set and the GPU arena reject sizes they cannot serve, and a scan
 * that runs off the end of the bit set ends instead of indexing past its arrays.
 */
public class BitSetAndArenaVerification {
    public static void main(String[] args) throws Exception {
        for (int bad : new int[]{0, -1, 65}) {
            expectThrow("bit set count " + bad, () -> new HierarchicalBitSet(1 << 20).allocateNextConsecutiveCounted(bad));
        }
        for (int count : new int[]{1, 8, 64}) {
            var set = new HierarchicalBitSet(1 << 20);
            set.allocateNextConsecutiveCounted(3);//Offset the next run from the word start
            int base = set.allocateNextConsecutiveCounted(count);
            check(base == 3, "run of " + count + " starts at 3, got " + base);
            check(set.getCount() == 3 + count, "run of " + count + " sets " + count + " bits, count " + set.getCount());
            check(set.allocateNextConsecutiveCounted(count) == 3 + count, "next run of " + count + " follows it");
        }

        //A word that claims free space whose children are all full: the scan moves to the next A bit, finds none and
        // used to index B[64]
        var set = new HierarchicalBitSet();
        var a = HierarchicalBitSet.class.getDeclaredField("A");
        var b = HierarchicalBitSet.class.getDeclaredField("B");
        a.setAccessible(true);
        b.setAccessible(true);
        a.setLong(set, ~1L);
        ((long[]) b.get(set))[0] = -1L;
        int id = set.allocateNextConsecutiveCounted(1);
        check(id < 0, "scan past the last word gives no id, got " + id);

        for (int bad : new int[]{0, -1, 1 << 30}) {
            expectThrow("arena size " + bad, () -> new AllocationArena().alloc(bad));
        }
        var arena = new AllocationArena();
        long first = arena.alloc(100), second = arena.alloc(50);
        check(first == 0 && second == 100, "arena hands out 0 then 100, got " + first + " and " + second);
        System.out.println("OK: bit set counts 1-64, the end-of-set scan and arena sizes");
    }

    private static void expectThrow(String what, Runnable action) {
        try {
            action.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        fail(what + " was accepted");
    }

    private static void check(boolean ok, String what) {
        if (!ok) fail(what);
    }

    private static void fail(String what) {
        System.out.println("FAILED: " + what);
        System.exit(1);
    }
}
