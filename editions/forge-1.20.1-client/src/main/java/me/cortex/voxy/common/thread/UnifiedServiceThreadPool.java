package me.cortex.voxy.common.thread;

import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.util.Pair;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

public class UnifiedServiceThreadPool {
    public final ServiceManager serviceManager;
    public final MultiThreadPrioritySemaphore groupSemaphore;

    private final MultiThreadPrioritySemaphore.Block selfBlock;
    private final ThreadGroup dedicatedPool;
    private final List<Thread> threads = new ArrayList<>();
    private int threadId = 0;
    private int pendingExits = 0;//workers already told to exit that have not left the list yet (guarded by threads)

    public UnifiedServiceThreadPool() {
        this.dedicatedPool = new ThreadGroup("Voxy Dedicated Service");
        this.serviceManager = new ServiceManager(this::release);
        this.groupSemaphore = new MultiThreadPrioritySemaphore(this.serviceManager::tryRunAJob);

        this.selfBlock = this.groupSemaphore.createBlock();
    }

    private final void release(int i) {this.groupSemaphore.pooledRelease(i);}

    //Never waits: callers are on the render thread, and surplus workers leave on their own after their current job
    public boolean setNumThreads(int threads) {
        synchronized (this.threads) {
            int diff = threads - (this.threads.size() - this.pendingExits);
            if (diff==0) return false;//Already correct
            if (diff<0) {//Remove threads
                this.pendingExits += -diff;
                this.selfBlock.release(-diff);
            } else {//Add threads
                for (int i = 0; i < diff; i++) {
                    var t = new Thread(this.dedicatedPool, this::workerThread, "Dedicated Voxy Worker #"+(this.threadId++));
                    t.setPriority(3);
                    t.setDaemon(true);
                    this.threads.add(t);
                    t.start();
                }
            }
        }
        return true;
    }

    private void workerThread() {
        try {
            this.selfBlock.acquire();//This is stupid but it works
        } catch (Throwable e) {
            Logger.error("Voxy worker thread '" + Thread.currentThread().getName() + "' died with an exception", e);
        } finally {
            //We are exiting, remove self from list of threads (always, else setNumThreads/shutdown wait forever)
            synchronized (this.threads) {
                this.threads.remove(Thread.currentThread());
                if (this.pendingExits > 0) this.pendingExits--;
            }
        }
    }

    public void shutdown() {
        try {
            this.serviceManager.shutdown();
        } finally {
            //Always release the workers, else they stay parked forever holding the manager, services and contexts
            this.selfBlock.release(10000);
            long deadline = System.nanoTime() + 10_000_000_000L;
            while (true) {
                synchronized (this.threads) {
                    if (this.threads.isEmpty()) {
                        break;
                    }
                }
                if (System.nanoTime() > deadline) {
                    Logger.error("Voxy worker threads did not exit within 10s of shutdown");
                    break;
                }
                try {
                    Thread.sleep(20);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            this.selfBlock.free();
        }
    }


    public static void main(String[] args) {
        var ustp = new UnifiedServiceThreadPool();

        AtomicInteger cc = new AtomicInteger();
        AtomicInteger cnt = new AtomicInteger();

        var s1 = ustp.serviceManager.createService(()->{
            AtomicBoolean cleaned = new AtomicBoolean();
            AtomicInteger a = new AtomicInteger();
            return new Pair<>(()->{
                if (cleaned.get()) {
                    System.err.println("TRIED EXECUTING CLEANED CTX");
                } else {
                    a.incrementAndGet();
                    cnt.incrementAndGet();
                }
            }, ()->{
                if (cleaned.getAndSet(true)) {
                    System.err.println("TRIED DOUBLE CLEANING A VALUE");
                } else {
                    System.out.println("Cleaned ref, exec: " + a.get());
                    cc.incrementAndGet();
                }
            });
        }, 1);

        for (int i = 0; i < 1000; i++) {
            s1.execute();
        }
        ustp.setNumThreads(1);
        ustp.setNumThreads(10);
        ustp.setNumThreads(0);
        ustp.setNumThreads(1);
        s1.blockTillEmpty();
        s1.shutdown();
        ustp.shutdown();
        System.out.println(cnt);
    }
}
