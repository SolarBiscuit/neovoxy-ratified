package me.cortex.voxy.client.compat;

import me.cortex.voxy.common.thread.MultiThreadPrioritySemaphore;

import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

//Every permit operation of Semaphore must go to the block: one that is not overridden works on this object's own (always
// empty) semaphore, so a release is lost or an acquire blocks forever
public class SemaphoreBlockImpersonator extends Semaphore {
    private final MultiThreadPrioritySemaphore.Block block;
    public SemaphoreBlockImpersonator(MultiThreadPrioritySemaphore.Block block) {
        super(0);
        this.block = block;
    }

    @Override
    public void release() {
        this.block.release(1);
    }

    @Override
    public void release(int permits) {
        if (permits < 0) throw new IllegalArgumentException();
        this.block.release(permits);
    }

    @Override
    public void acquireUninterruptibly() {
        this.block.acquire();
    }

    @Override
    public void acquire(int permits) throws InterruptedException {
        this.acquireUninterruptibly(permits);
    }

    @Override
    public void acquireUninterruptibly(int permits) {
        if (permits < 0) throw new IllegalArgumentException();
        for (int i = 0; i < permits; i++) {
            this.block.acquire();
        }
    }

    @Override
    public boolean tryAcquire(int permits) {
        if (permits < 0) throw new IllegalArgumentException();
        for (int i = 0; i < permits; i++) {
            if (!this.block.tryAcquire()) {
                if (i != 0) this.block.release(i);//All or nothing
                return false;
            }
        }
        return true;
    }

    @Override
    public boolean tryAcquire(long timeout, TimeUnit unit) throws InterruptedException {
        return this.tryAcquire(1, timeout, unit);
    }

    @Override
    public boolean tryAcquire(int permits, long timeout, TimeUnit unit) throws InterruptedException {
        long deadline = System.nanoTime() + unit.toNanos(timeout);
        while (true) {
            if (Thread.interrupted()) throw new InterruptedException();
            if (this.tryAcquire(permits)) return true;
            long left = deadline - System.nanoTime();
            if (left <= 0) return false;
            java.util.concurrent.locks.LockSupport.parkNanos(this, Math.min(left, 100_000L));
        }
    }

    @Override
    public int drainPermits() {
        int drained = 0;
        while (this.block.tryAcquire()) drained++;
        return drained;
    }

    @Override
    public void acquire() throws InterruptedException {
        this.block.acquire();
    }

    @Override
    public boolean tryAcquire() {
        return this.block.tryAcquire();
    }

    @Override
    public int availablePermits() {
        return this.block.availablePermits();
    }
}
