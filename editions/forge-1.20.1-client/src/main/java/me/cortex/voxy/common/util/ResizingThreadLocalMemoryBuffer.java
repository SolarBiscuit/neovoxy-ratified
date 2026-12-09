package me.cortex.voxy.common.util;

import java.lang.ref.Cleaner;

import static me.cortex.voxy.common.util.GlobalCleaner.CLEANER;

public class ResizingThreadLocalMemoryBuffer {
    /**
     * One thread's buffer. {@code previous} keeps every buffer this thread outgrew alive: callers hand out
     * untracked references to the scratch (the compressors return a view of it), so freeing the old buffer inside
     * {@link #get(long)} could leave a live view pointing at freed memory. Growth doubles, so the retired chain
     * is at most the size of the current buffer; the whole chain is freed by the cleaner once the thread is gone.
     */
    private record Holder(Cleaner.Cleanable cleanable, MemoryBuffer buffer, Holder previous) {}

    private static Holder createMemoryBuffer(long size, Holder previous) {
        var buffer = new MemoryBuffer(size);
        var ref = MemoryBuffer.createUntrackedUnfreeableRawFrom(buffer.address, buffer.size);
        var cleanable = CLEANER.register(ref, buffer::free);
        return new Holder(cleanable, ref, previous);
    }

    private final ThreadLocal<Holder> threadLocal;

    public ResizingThreadLocalMemoryBuffer(long initalSize) {
        this.threadLocal = ThreadLocal.withInitial(()->createMemoryBuffer(initalSize, null));
    }

    public MemoryBuffer get() {
        return this.threadLocal.get().buffer();
    }

    public MemoryBuffer get(long minSize) {
        var current = this.threadLocal.get();
        if (current.buffer().size<minSize) {
            //Not big enough: never free here (see Holder), retire the old buffer into the chain instead
            long size = Math.max(minSize+1024, current.buffer().size*2);//+1kb / doubling stops constant resizes
            current = createMemoryBuffer(size, current);
            this.threadLocal.set(current);
        }
        return current.buffer();
    }
}
