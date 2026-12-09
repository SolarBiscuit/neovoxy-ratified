package me.cortex.voxy.common.thread;

import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.util.Pair;
import me.cortex.voxy.common.util.TrackedObject;

import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

public class PerThreadContextExecutor extends TrackedObject {
    private static final class ThreadContext {
        private final Runnable execute;
        private final Runnable cleanup;

        private ThreadContext(Pair<Runnable, Runnable> wrap) {
            this(wrap.left(), wrap.right());
        }

        private ThreadContext(Runnable execute, Runnable cleanup) {
            this.execute = execute;
            this.cleanup = cleanup;
        }
    }

    private static record ThreadObj(long id) implements LongSupplier {
        private static final AtomicLong IDENTIFIER = new AtomicLong();
        public ThreadObj() {
            this(IDENTIFIER.getAndIncrement());
        }

        @Override
        public long getAsLong() {
            return this.id;
        }
    }

    private static final ThreadLocal<ThreadObj> THREAD_CTX = ThreadLocal.withInitial(ThreadObj::new);
    private final WeakConcurrentCleanableHashMap<ThreadObj, ThreadContext> contexts = new WeakConcurrentCleanableHashMap<>(this::ctxCleaner); //TODO: a custom weak concurrent hashmap that can enqueue values when the value is purged
    private final Supplier<ThreadContext> contextFactory;
    private final Consumer<Exception> exceptionHandler;

    private final AtomicInteger currentRunning = new AtomicInteger();
    private volatile boolean isLive = true;

    PerThreadContextExecutor(Supplier<Pair<Runnable, Runnable>> ctxFactory) {
        this(ctxFactory, (e)->{
            Logger.error("Executor had the following exception",e);
        });
    }
    PerThreadContextExecutor(Supplier<Pair<Runnable, Runnable>> ctxFactory, Consumer<Exception> exceptionHandler) {
        this.contextFactory = ()->new ThreadContext(ctxFactory.get());
        this.exceptionHandler = exceptionHandler;
    }

    private void ctxCleaner(ThreadContext ctx) {
        try {
            ctx.cleanup.run();
        } catch (Exception e) {
            this.exceptionHandler.accept(e);
        }
    }

    /** The job ran (or threw, with its exception reported). */
    static final int RAN = 0;
    /** The executor is shut down; the job did not run. */
    static final int SHUT_DOWN = 1;
    /** This thread's context could not be created (reported); the job did not run and its queue entry is still there. */
    static final int NO_CONTEXT = 2;

    //Never throws: the job and running counts must stay balanced or shutdown waits forever
    int run() {
        this.currentRunning.incrementAndGet();
        try {
            if (!this.isLive) {
                this.exceptionHandler.accept(new IllegalStateException("Executor is in shutdown"));
                return SHUT_DOWN;
            }
            ThreadContext ctx;
            try {
                ctx = this.contexts.computeIfAbsent(THREAD_CTX.get(), this.contextFactory);
            } catch (Throwable t) {
                //1.45.1: was counted as a consumed job, leaving the service's queued entry without a permit (a mesh
                // position or an ingest that never ran again, the latter holding its world reference)
                this.report(t);
                return NO_CONTEXT;
            }
            try {
                ctx.execute.run();
            } catch (Throwable t) {
                this.report(t);
            }
            return RAN;
        } finally {
            this.currentRunning.decrementAndGet();
        }
    }

    private void report(Throwable t) {
        try {
            this.exceptionHandler.accept(t instanceof Exception e ? e : new RuntimeException(t));
        } catch (Throwable ignored) {
        }
    }

    public void shutdown() {
        if (!this.isLive) {
            throw new IllegalStateException("Tried shutting down a executor twice");
        }
        this.isLive = false;
        int spins = 0;
        while (this.currentRunning.get() != 0) {
            //Running jobs finish on their own; back off instead of burning the (usually render) thread
            if (++spins < 1000) {
                Thread.onSpinWait();
            } else {
                java.util.concurrent.locks.LockSupport.parkNanos(200_000L);
            }
        }
        for (var ctx : this.contexts.clear()) {
            try {
                ctx.cleanup.run();
            } catch (Throwable t) {
                this.report(t);
            }
        }

        this.free0();
    }

    @Override
    public void free() {
        this.shutdown();
    }

    public boolean isLive() {
        return this.isLive;
    }


    private static void inner(PerThreadContextExecutor s) throws InterruptedException {
        Thread[] t = new Thread[1<<8];
        Random r = new Random(19874396);
        for (int i = 0; i<t.length; i++) {
            long rs = r.nextLong();
            t[i] = new Thread(()->{
                s.run();
                Random lr = new Random(rs);
                while (lr.nextFloat()<0.9) {
                    s.run();
                    try {
                        Thread.sleep((long) (100*lr.nextFloat()));
                    } catch (InterruptedException e) {
                        throw new RuntimeException(e);
                    }
                }
            });
            t[i].start();
        }

        for (var tt : t) {
            tt.join();
        }
    }

    public static void main(String[] args) throws InterruptedException {
        AtomicInteger cc = new AtomicInteger();
        var s = new PerThreadContextExecutor(()->{
            AtomicBoolean cleaned = new AtomicBoolean();
            int[] a = new int[1];
            return new Pair<>(()->{
                if (cleaned.get()) {
                    System.err.println("TRIED EXECUTING CLEANED CTX");
                } else {
                    a[0]++;
                }
            }, ()->{
                if (cleaned.getAndSet(true)) {
                    System.err.println("TRIED DOUBLE CLEANING A VALUE");
                } else {
                    System.out.println("Cleaned ref, exec: " + a[0]);
                    cc.incrementAndGet();
                }
            });
        });
        inner(s);
        System.gc();
        s.shutdown();
        System.err.println(cc.get());
    }
}
