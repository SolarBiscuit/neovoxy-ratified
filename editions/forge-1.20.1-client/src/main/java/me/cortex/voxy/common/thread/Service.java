package me.cortex.voxy.common.thread;

import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.util.Pair;

import java.util.concurrent.Semaphore;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

public class Service {
    private final PerThreadContextExecutor executor;
    private final ServiceManager sm;
    final long weight;
    final String name;
    final BooleanSupplier limiter;

    private final Semaphore tasks = new Semaphore(0);
    //Serializes execute()'s stopping check + permit release against shutdown()'s stopping flag + drain
    // so a permit can never be released after shutdown has drained the remaining tasks
    private final Object stateLock = new Object();
    private volatile boolean isLive = true;
    private volatile boolean isStopping = false;

    Service(Supplier<Pair<Runnable, Runnable>> ctxSupplier, ServiceManager sm, long weight, String name, BooleanSupplier limiter) {
        this.sm = sm;
        this.weight = weight;
        this.name = name;
        this.limiter = limiter;

        this.executor = new PerThreadContextExecutor(ctxSupplier, e->sm.handleException(this, e));
    }

    //1.47.2: jobs offered while the service was stopping, and whether a late offer was already reported
    private final java.util.concurrent.atomic.AtomicInteger refused = new java.util.concurrent.atomic.AtomicInteger();
    private volatile boolean refusedAfterDeathLogged = false;

    //Returns true if the job was submitted, false if the service is stopping (the job will never run,
    // so the caller is responsible for undoing/cleaning up whatever it queued for the job)
    //1.47.2: a refusal while the service shuts down is the expected race (mesh and ingest threads keep offering work
    // until the renderer that owns the service is gone; every caller rolls its job back) and is counted for one INFO
    // line from shutdown(). It logged an ERROR per call before: 10 lines at each renderer rebuild in RatPack 2.9.
    // An offer after shutdown() has finished still warns, once per service: something kept a stale reference
    public boolean execute() {
        synchronized (this.stateLock) {
            if (this.isStopping) {
                this.refused.incrementAndGet();
                if (!this.isLive && !this.refusedAfterDeathLogged) {
                    this.refusedAfterDeathLogged = true;
                    Logger.warn("Tried executing on a dead service (" + this.name + "); further offers to it are dropped silently");
                }
                return false;
            }
            //Count before publishing the permit: a worker may take the permit and decrement the count immediately
            if (!this.sm.countJob()) {
                return false;
            }
            this.tasks.release();
            this.sm.wakeForJob();
        }
        return true;
    }

    boolean runJob() {
        if (this.isStopping||!this.isLive) {
            return false;
        }
        if (!this.tasks.tryAcquire()) {
            //Failed to get the job, probably due to a race condition
            return false;
        }
        int result = this.executor.run();//Run the job
        if (result == PerThreadContextExecutor.SHUT_DOWN) {
            //The executor was shutdown concurrently, the permit we took is no longer counted by the shutdown drain
            // so remove it from the manager job count ourselves
            this.sm.remJobs(1);
            return false;
        }
        if (result == PerThreadContextExecutor.NO_CONTEXT) {
            return this.contextFailed();
        }
        this.contextFailures.set(0);
        return true;
    }

    private static final int MAX_CONTEXT_FAILURES = 64;
    private final java.util.concurrent.atomic.AtomicInteger contextFailures = new java.util.concurrent.atomic.AtomicInteger();

    /**
     * The worker's context could not be created, so the job never ran and its queue entry is still there: give the
     * permit back (after a short pause, so a factory that keeps failing cannot spin a core) and report "not run". After
     * {@value #MAX_CONTEXT_FAILURES} failures in a row the job is dropped (counted as consumed) instead.
     */
    private boolean contextFailed() {
        if (this.contextFailures.incrementAndGet() > MAX_CONTEXT_FAILURES) {
            return true;
        }
        java.util.concurrent.locks.LockSupport.parkNanos(5_000_000L);
        synchronized (this.stateLock) {
            if (!this.isStopping) {
                this.tasks.release();//still counted by the manager: runJob returns false, so it is not decremented
                return false;
            }
        }
        //Stopping: the shutdown drain no longer sees this permit, uncount it here
        this.sm.remJobs(1);
        return false;
    }

    public boolean isLive() {
        return this.isLive&&!this.isStopping;
    }

    public int numJobs() {
        return this.tasks.availablePermits();
    }

    public void blockTillEmpty() {
        while (this.isLive() && this.numJobs() != 0) {
            Thread.yield();
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                throw new RuntimeException(e);
            }
        }
    }

    public int shutdown() {
        synchronized (this.stateLock) {
            if (this.isStopping) {
                throw new IllegalStateException("Service not live");
            }
            this.isStopping = true;//First mark the service as stopping
        }
        int remaining = 0;
        try {
            this.sm.removeService(this);//Remove the service this is so that new jobs are never executed
            this.executor.shutdown();//Await shutdown of all running jobs
        } finally {
            //Always drain and uncount, even if a context cleanup threw: leftover counted jobs hang the manager shutdown
            remaining = this.tasks.drainPermits();//Drain the remaining tasks to 0
            this.isLive = false;//Mark the service as dead
            this.sm.remJobs(remaining);
        }
        int refusedJobs = this.refused.get();
        if (refusedJobs != 0) {
            Logger.info(this.name + ": " + refusedJobs + " job(s) offered while it shut down were not queued (expected while the LOD renderer is rebuilt or the world is left)");
        }
        return remaining;
    }

    public boolean steal() {
        if (!this.tasks.tryAcquire()) {
            return false;
        }
        this.sm.remJobs(1);
        return true;
    }

    public int drain() {
        int tasks = this.tasks.drainPermits();
        if (tasks != 0) {
            this.sm.remJobs(tasks);
        }
        return tasks;
    }
}
