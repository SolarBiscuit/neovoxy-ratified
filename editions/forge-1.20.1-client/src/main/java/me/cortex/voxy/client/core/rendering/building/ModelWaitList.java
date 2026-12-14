package me.cortex.voxy.client.core.rendering.building;

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;

import java.util.ArrayList;
import java.util.function.Consumer;
import java.util.function.IntPredicate;

/**
 * Tasks that cannot run until the model of one block id exists. They used to be put straight back into the mesh queue, so
 * while a new area or a big modpack baked its models the workers kept building (and throwing away) the same meshes.
 *
 * <p>No wake-up can be lost: {@link #park} tests the id under the lock {@link #wake} takes after the model was published,
 * so either the parker sees the model and refuses, or the publisher sees the parked task.
 */
public final class ModelWaitList<T> {
    private final IntPredicate isReady;
    private final Int2ObjectOpenHashMap<ArrayList<T>> waiting = new Int2ObjectOpenHashMap<>();
    private volatile int size;
    private boolean closed;

    public ModelWaitList(IntPredicate isReady) {
        this.isReady = isReady;
    }

    /** False when the task must be queued normally: the model is already there, or the list was closed. */
    public synchronized boolean park(int id, T task) {
        if (this.closed || this.isReady.test(id)) return false;
        this.waiting.computeIfAbsent(id, key -> new ArrayList<>(4)).add(task);
        this.size++;
        return true;
    }

    /**
     * Call after the model of {@code id} became visible to isReady. {@code requeue} runs under the lock and before the size
     * drops, so a task is always counted either here or in the queue. Returns the number of tasks handed over.
     */
    public synchronized int wake(int id, Consumer<T> requeue) {
        var tasks = this.waiting.remove(id);
        if (tasks == null) return 0;
        tasks.forEach(requeue);
        this.size -= tasks.size();
        return tasks.size();
    }

    /** Hands every parked task to {@code release} and refuses new ones. */
    public synchronized void close(Consumer<T> release) {
        this.closed = true;
        for (var tasks : this.waiting.values()) {
            tasks.forEach(release);
            this.size -= tasks.size();
        }
        this.waiting.clear();
    }

    public int size() {
        return this.size;
    }
}
