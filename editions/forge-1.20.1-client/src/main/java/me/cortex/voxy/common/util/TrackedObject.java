package me.cortex.voxy.common.util;

import me.cortex.voxy.common.Logger;
import me.cortex.voxy.commonImpl.VoxyCommon;

import java.lang.ref.Cleaner;

import static me.cortex.voxy.common.util.GlobalCleaner.CLEANER;

public abstract class TrackedObject {
    //TODO: maybe make this false? for performance overhead?
    public static final boolean TRACK_OBJECT_ALLOCATIONS = VoxyCommon.isVerificationFlagOn("ensureTrackedObjectsAreFreed", true);
    public static final boolean TRACK_OBJECT_ALLOCATION_STACKS = VoxyCommon.isVerificationFlagOn("trackObjectAllocationStacks");

    //1.48.0 (M28): two plain fields. Every object had a record, a boolean[1] and (when tracked) a capturing lambda, also
    // with tracking off, and a MemoryBuffer is made for every section load, save and compression
    private boolean freed;
    private final Leak leak;
    private final Cleaner.Cleanable cleanable;

    protected TrackedObject() {
        this(true);
    }

    protected TrackedObject(boolean shouldTrack) {
        this(null, shouldTrack);
    }

    /** @param forObj the object whose collection is watched; null = this one */
    protected TrackedObject(Object forObj, boolean shouldTrack) {
        if (TRACK_OBJECT_ALLOCATIONS && shouldTrack) {
            Object watched = forObj == null ? this : forObj;
            this.leak = new Leak(watched.getClass().getName(), TRACK_OBJECT_ALLOCATION_STACKS ? new Throwable() : null);
            this.cleanable = CLEANER.register(watched, this.leak);
        } else {
            this.leak = null;
            this.cleanable = null;
        }
        var construction = CONSTRUCTION.get();
        if (construction != null) construction.add(this);
    }

    private static final ThreadLocal<java.util.ArrayList<TrackedObject>> CONSTRUCTION = new ThreadLocal<>();

    /**
     * Runs a constructor that makes several tracked objects (buffers, shaders, framebuffers); when it throws, the ones
     * this thread made meanwhile are freed, newest first. 1.48.0 (M16): most of them live in fields, so nobody could free
     * them then, and a failed LOD renderer (video memory full, a shader that does not compile) is created again.
     */
    public static <T> T freeOnFailure(java.util.function.Supplier<T> constructor) {
        var outer = CONSTRUCTION.get();
        var made = new java.util.ArrayList<TrackedObject>();
        CONSTRUCTION.set(made);
        try {
            return constructor.get();
        } catch (Throwable t) {
            for (int i = made.size() - 1; i >= 0; i--) {
                try {
                    if (!made.get(i).isFreed()) made.get(i).free();
                } catch (Throwable suppressed) {
                    t.addSuppressed(suppressed);
                }
            }
            throw t;
        } finally {
            if (outer == null) CONSTRUCTION.remove(); else CONSTRUCTION.set(outer);
        }
    }

    protected void free0() {
        if (this.isFreed()) {
            throw new IllegalStateException("Object " + this + " was double freed.");
        }
        this.freed = true;
        if (this.leak != null) {
            this.leak.freed = true;
            this.cleanable.clean();
        }
    }

    public abstract void free();

    public void assertNotFreed() {
        if (isFreed()) {
            throw new IllegalStateException("Object " + this + " should not be free, but is");
        }
    }

    public boolean isFreed() {
        return this.freed;
    }

    /** Runs when the watched object was collected (or freed); must not reference it. */
    private static final class Leak implements Runnable {
        private final String type;
        private final Throwable allocation;
        private volatile boolean freed;

        private Leak(String type, Throwable allocation) {
            this.type = type;
            this.allocation = allocation;
        }

        @Override
        public void run() {
            if (!this.freed) {
                Logger.error("Object named: " + this.type + " was not freed, location at:\n",
                        this.allocation == null ? "Enable allocation stack tracing" : this.allocation);
            }
        }
    }

    public static final class TrackedObjectObject extends TrackedObject {
        private TrackedObjectObject(Object forObj) {
            super(forObj, true);
        }

        @Override
        public void free() {
            this.free0();
        }
    }

    public static TrackedObject createTrackedObject(Object forObj) {
        return new TrackedObjectObject(forObj);
    }

}
