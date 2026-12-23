package me.cortex.voxy.common.thread;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * verifyWeakMap (1.47.8): the per-thread context map of the services. Under concurrent inserts, key collection, cleanup and
 * clear, every value is cleaned or handed back exactly once and the count ends equal to the contents.
 */
public class WeakMapVerification {
    private record Key(long id) implements LongSupplier {
        @Override
        public long getAsLong() {
            return this.id;
        }
    }

    private static final class Value {
        final AtomicInteger released = new AtomicInteger();
    }

    public static void main(String[] args) throws Exception {
        racedInsert();
        for (int round = 0; round < 40; round++) concurrent(round);
        System.out.println("OK: a lost insert is cleaned, and 40 rounds of insert, collect, cleanup and clear release each value once");
    }

    //The factory runs outside the lock, so the same key can be inserted meanwhile (here: by the factory itself)
    private static void racedInsert() {
        List<Value> cleaned = new ArrayList<>();
        var map = new WeakConcurrentCleanableHashMap<Key, Value>(cleaned::add);
        var key = new Key(7);
        var winner = new Value();
        var loser = new Value();
        var got = map.computeIfAbsent(key, () -> {
            map.computeIfAbsent(key, () -> winner);
            return loser;
        });
        check(got == winner, "the first insert wins");
        check(cleaned.size() == 1 && cleaned.get(0) == loser, "the lost value is cleaned, got " + cleaned.size());
        check(map.size() == 1, "one entry is counted, got " + map.size());
        check(map.clear().equals(List.of(winner)) && map.size() == 0, "clear hands back the entry");
        java.lang.ref.Reference.reachabilityFence(key);
    }

    private static void concurrent(int round) throws Exception {
        Set<Value> all = Collections.synchronizedSet(Collections.newSetFromMap(new IdentityHashMap<>()));
        var map = new WeakConcurrentCleanableHashMap<Key, Value>(value -> value.released.incrementAndGet());
        var ids = new AtomicLong();
        int threads = 8;
        var barrier = new CyclicBarrier(threads + 1);
        var failure = new Throwable[1];
        var kept = new ArrayList<List<Key>>();
        var workers = new ArrayList<Thread>();
        for (int t = 0; t < threads; t++) {
            List<Key> mine = new ArrayList<>();
            kept.add(mine);
            boolean clears = t == 0;
            var worker = new Thread(() -> {
                try {
                    barrier.await();
                    for (int i = 0; i < 2000; i++) {
                        var key = new Key(ids.getAndIncrement());
                        map.computeIfAbsent(key, () -> {
                            var value = new Value();
                            all.add(value);
                            return value;
                        });
                        if (i % 3 == 0) mine.add(key);//The others are garbage at once
                        if (clears && i % 100 == 0) {
                            for (var value : map.clear()) value.released.incrementAndGet();
                        }
                        check(map.size() >= 0, "the count went negative");
                    }
                } catch (Throwable e) {
                    synchronized (failure) {
                        failure[0] = e;
                    }
                }
            });
            workers.add(worker);
            worker.start();
        }
        barrier.await();
        if (round % 8 == 0) System.gc();
        for (var worker : workers) worker.join();
        if (failure[0] != null) throw new AssertionError("round " + round, failure[0]);
        int counted = map.size();
        var rest = map.clear();//cleans collected keys first, so at most the counted entries are left
        check(rest.size() <= counted, "round " + round + ": " + rest.size() + " entries but " + counted + " counted");
        for (var value : rest) value.released.incrementAndGet();
        check(map.size() == 0, "round " + round + ": empty after clear, got " + map.size());
        for (var value : all) {
            check(value.released.get() == 1, "round " + round + ": a value was released " + value.released.get() + " times");
        }
        check(all.size() == threads * 2000, "every insert made one value");
        java.lang.ref.Reference.reachabilityFence(kept);
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }
}
