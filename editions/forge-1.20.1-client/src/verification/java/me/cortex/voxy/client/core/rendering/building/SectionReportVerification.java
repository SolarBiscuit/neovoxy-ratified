package me.cortex.voxy.client.core.rendering.building;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import me.cortex.voxy.common.world.WorldEngine;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * verifySectionReport (1.49.0): the report queue holds each section once, hands out every one of them, takes a section
 * again once its report has started, and its "nothing" value is no section.
 */
public class SectionReportVerification {
    public static void main(String[] args) throws Exception {
        var queue = new SectionReportQueue();
        check(queue.poll() == SectionReportQueue.NONE, "empty");
        queue.addAll(LongArrayList.of(5, 6, 7));
        queue.addAll(LongArrayList.of(6, 8));
        check(queue.size() == 4, "a waiting section is not queued twice");
        check(queue.poll() == 5, "oldest first");
        queue.addAll(LongArrayList.of(5));
        check(queue.size() == 4 && queue.poll() == 6 && queue.poll() == 7 && queue.poll() == 8 && queue.poll() == 5, "a started section is queued again");
        queue.addAll(LongArrayList.of(1, 2));
        queue.clear();
        check(queue.size() == 0 && queue.poll() == SectionReportQueue.NONE, "clear");
        for (int level = 0; level <= WorldEngine.MAX_LOD_LAYER; level++) {
            check(WorldEngine.getWorldSectionId(level, -1, -1, -1) != SectionReportQueue.NONE, "NONE is no section of level " + level);
        }

        //Requests and workers at once: every section is handed out at least once after the last request for it
        int sections = 20_000;
        var all = new LongArrayList();
        for (int i = 0; i < sections; i++) all.add(i);
        var seen = new ConcurrentHashMap<Long, AtomicInteger>();
        queue.addAll(all);
        Thread[] workers = new Thread[4];
        for (int t = 0; t < workers.length; t++) {
            workers[t] = new Thread(() -> {
                for (long pos; (pos = queue.poll()) != SectionReportQueue.NONE; ) {
                    seen.computeIfAbsent(pos, k -> new AtomicInteger()).incrementAndGet();
                }
            });
            workers[t].start();
        }
        queue.addAll(all);
        for (Thread worker : workers) worker.join();
        for (long pos; (pos = queue.poll()) != SectionReportQueue.NONE; ) seen.computeIfAbsent(pos, k -> new AtomicInteger()).incrementAndGet();
        check(seen.size() == sections, "every section handed out, got " + seen.size());
        check(seen.values().stream().allMatch(n -> n.get() <= 2), "at most once per request");
        System.out.println("OK: section report queue");
    }

    private static void check(boolean ok, String what) {
        if (!ok) {
            System.out.println("FAILED: " + what);
            System.exit(1);
        }
    }
}
