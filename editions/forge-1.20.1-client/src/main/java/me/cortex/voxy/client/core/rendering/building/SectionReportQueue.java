package me.cortex.voxy.client.core.rendering.building;

import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongList;

/**
 * 1.49.0: section positions waiting to be reported to the shader extensions, each at most once, oldest first. A position
 * leaves the queue before its report starts, so asking again during the report queues it again. Any thread.
 */
final class SectionReportQueue {
    /** Nothing is waiting. Not a section position: its level would be 15. */
    static final long NONE = -1L;

    private final LongLinkedOpenHashSet waiting = new LongLinkedOpenHashSet();

    synchronized void addAll(LongList positions) {
        this.waiting.addAll(positions);
    }

    synchronized long poll() {
        return this.waiting.isEmpty() ? NONE : this.waiting.removeFirstLong();
    }

    synchronized int size() {
        return this.waiting.size();
    }

    synchronized void clear() {
        this.waiting.clear();
        this.waiting.trim();
    }
}
