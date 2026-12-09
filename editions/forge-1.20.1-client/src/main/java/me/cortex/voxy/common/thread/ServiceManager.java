package me.cortex.voxy.common.thread;

import it.unimi.dsi.fastutil.HashCommon;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.util.Pair;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;
import java.util.function.Supplier;

public class ServiceManager {
    private static final class ThreadCtx {
        int shiftFactor = 0;
        long seed;//Random seed used for selecting service

        ThreadCtx() {
            this.seed = HashCommon.murmurHash3(System.nanoTime()^System.identityHashCode(this));
        }

        long rand(long size) {
            return ((this.seed = HashCommon.mix(this.seed))>>>1)%size;//non-negative, so the weights are respected
        }
    }

    private final IntConsumer jobRelease;
    private final ThreadLocal<ThreadCtx> accelerationContext = ThreadLocal.withInitial(ThreadCtx::new);
    private final AtomicInteger totalJobs = new AtomicInteger();
    private volatile Service[] services = new Service[0];
    private volatile boolean isShutdown = false;

    public ServiceManager(IntConsumer jobRelease) {
        this.jobRelease = jobRelease;
    }


    public Service createServiceNoCleanup(Supplier<Runnable> ctxFactory, long weight) {
        return this.createService(()->new Pair<>(ctxFactory.get(), ()->{}), weight, "");
    }

    public Service createServiceNoCleanup(Supplier<Runnable> ctxFactory, long weight, String name) {
        return this.createService(()->new Pair<>(ctxFactory.get(), ()->{}), weight, name);
    }

    public Service createService(Supplier<Pair<Runnable, Runnable>> ctxFactory, long weight) {
        return this.createService(ctxFactory, weight, "");
    }

    public Service createService(Supplier<Pair<Runnable, Runnable>> ctxFactory, long weight, String name) {
        return this.createService(ctxFactory, weight, name, null);
    }
    public synchronized Service createService(Supplier<Pair<Runnable, Runnable>> ctxFactory, long weight, String name, BooleanSupplier limiter) {
        if (this.isShutdown) {
            throw new IllegalStateException("Service manager is shut down, cannot create service '" + name + "'");
        }
        Service newService = new Service(ctxFactory, this, weight, name, limiter);
        var newServices = Arrays.copyOf(this.services, this.services.length+1);
        newServices[newServices.length-1] = newService;
        this.services = newServices;
        return newService;
    }

    public int tryRunAJob() {//Executes a single job on the current thread
        if (this.services.length == 0 || this.totalJobs.get() == 0) return 1;
        return this.runAJob0();
    }

    private int runAJob0() {//Executes a single job on the current thread
        if (this.services.length == 0) return 1;
        var ctx = this.accelerationContext.get();
        outer:
        while (true) {
            long skipMsk = 0;
            var services = this.services;//Capture the current services array
            if (services.length == 0) return 1;
            if (this.totalJobs.get()==0) return 1;
            long totalWeight = 0;
            int shiftFactor = ((ctx.shiftFactor++)&Integer.MAX_VALUE)%services.length;//We cycle and shift the starting service when choosing to prevent bias
            Service selectedService = null;
            for (int i = 0; i < services.length; i++) {
                var service = services[(i+shiftFactor)%services.length];
                if (!service.isLive()) {
                    Thread.yield();
                    continue outer;//We need to refetch the array and start over
                }
                if (service.limiter!=null && !service.limiter.getAsBoolean()) {
                    skipMsk |= 1L<<i;
                    continue;
                }
                long jc = service.numJobs();
                if (jc!=0&&selectedService==null) selectedService=service;
                totalWeight += jc * service.weight;
            }
            if (totalWeight == 0) return skipMsk!=0?3:2;

            long sample = ctx.rand(totalWeight);//Random number

            for (int i = 0; i < services.length; i++) {
                int idx = (i+shiftFactor)%services.length;
                var service = services[idx];
                if (service.limiter!=null && (((skipMsk&(1L<<i))!=0)|| !service.limiter.getAsBoolean())) {
                    skipMsk |= 1L<<i;
                    continue;
                }
                long jobs = service.numJobs();
                if (jobs == 0) continue;
                sample -= jobs * service.weight;
                if (sample<0) {
                    selectedService = service;
                    break;
                }
            }

            if (selectedService == null) {
                return skipMsk!=0?3:2;
            }

            if (!selectedService.isLive()) {
                continue;//Failed to select a live service, try again
            }

            if (!selectedService.runJob()) {
                //We failed to run the service, try again
                continue;
            }
            if (this.totalJobs.decrementAndGet() < 0) {
                this.clampNegativeJobs();
            }
            break;
        }
        return 0;
    }

    public void shutdown() {
        if (this.isShutdown) {
            throw new IllegalStateException("Service manager already shutdown");
        }
        this.isShutdown = true;
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (this.services.length != 0) {
            Service straggler = null;
            synchronized (this) {
                for (var s : this.services) {
                    if (s.isLive()) {
                        straggler = s;
                        break;
                    }
                }
            }
            if (straggler != null) {
                //An owner forgot (or failed) to shut its service down: do it here instead of aborting the pool shutdown,
                // which would leave the workers parked forever holding this manager and its contexts
                Logger.error("Service '" + straggler.name + "' was not in shutdown when the manager shut down, stopping it");
                try {
                    straggler.shutdown();
                } catch (Throwable t) {
                    Logger.error("Failed to stop service '" + straggler.name + "'", t);
                    synchronized (this) {
                        this.removeServiceIfPresent(straggler);
                    }
                }
                continue;
            }
            if (System.nanoTime() > deadline) {
                Logger.error("Service manager shutdown: services still stopping after 10s, continuing");
                break;
            }
            java.util.concurrent.locks.LockSupport.parkNanos(1_000_000L);
        }
        while (this.totalJobs.get()>0) {
            if (System.nanoTime() > deadline) {
                Logger.error("Service manager shutdown: " + this.totalJobs.get() + " jobs still counted after 10s, continuing");
                break;
            }
            java.util.concurrent.locks.LockSupport.parkNanos(1_000_000L);
        }
    }

    public boolean isShutdown() {
        return this.isShutdown;
    }

    private void removeServiceIfPresent(Service service) {
        for (var s : this.services) {
            if (s == service) {
                this.removeService(service);
                return;
            }
        }
    }

    private volatile boolean negativeLogged;

    private void clampNegativeJobs() {
        //A counting race must not kill a worker (or a Sodium builder thread running our jobs): log once and clamp
        this.totalJobs.updateAndGet(v -> Math.max(v, 0));
        if (!this.negativeLogged) {
            this.negativeLogged = true;
            Logger.error("Voxy service job count went negative; clamped to 0", new IllegalStateException());
        }
    }

    synchronized void removeService(Service service) {
        var services = this.services;
        var newServices = new Service[services.length-1];
        int j = 0;
        for (int i = 0; i < services.length; i++) {
            if (services[i] != service) {
                newServices[j++] = services[i];
            }
        }
        if (j != newServices.length) {
            throw new IllegalStateException("Could not find the service in the services array");
        }

        this.services = newServices;
    }

    //Service.execute: count the job before its permit becomes visible to workers, then wake one
    boolean countJob() {
        if (this.isShutdown) {
            return false;
        }
        this.totalJobs.incrementAndGet();
        return true;
    }

    void wakeForJob() {
        this.jobRelease.accept(1);
    }

    void remJobs(int remaining) {
        //TODO:FIXME: THIS NEEDS TO BUBBLE UP TO THE jobRelease thing
        // AFAK! if this is zero inside the runAJob loop, it must return

        if (this.totalJobs.addAndGet(-remaining)<0) {
            this.clampNegativeJobs();
        }
    }

    void handleException(Service service, Exception exception) {
        Logger.error("Service '"+service.name+"' on thread '"+Thread.currentThread().getName()+"' had an exception", exception);
    }
}
