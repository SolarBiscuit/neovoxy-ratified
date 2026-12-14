package me.cortex.voxy.client.core.rendering.building;

import me.cortex.voxy.client.compat.SemaphoreBlockImpersonator;
import me.cortex.voxy.client.core.util.ScanMesher2D;
import me.cortex.voxy.common.thread.MultiThreadPrioritySemaphore;

import java.util.ArrayList;
import java.util.Random;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;

/** verifyMeshing (1.47.0): the parts of the mesh scheduling and water merging that run without Minecraft or OpenGL. */
public class MeshingVerification {
    public static void main(String[] args) throws Exception {
        rowMerging();
        waitList();
        semaphore();
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            System.out.println("FAILED: " + message);
            System.exit(1);
        }
    }

    // ---- fluid tops ----

    private static final class Collector extends ScanMesher2D {
        final long[] covered = new long[32 * 32];
        int quads;

        @Override
        protected void emitQuad(int x, int z, int length, int width, long data) {
            check(data != 0 && length >= 1 && length <= 16 && width >= 1 && width <= 16, "quad size " + length + "x" + width);
            this.quads++;
            for (int dz = 0; dz < width; dz++) {
                for (int dx = 0; dx < length; dx++) {
                    int cx = x - dx, cz = z - dz;
                    check(cx >= 0 && cz >= 0 && cx < 32 && cz < 32, "cell outside the section");
                    check(this.covered[cx + cz * 32] == 0, "cell covered twice");
                    this.covered[cx + cz * 32] = data;
                }
            }
        }
    }

    private static int mesh(long[] cells) {
        var mesher = new Collector();
        long[] row = new long[32];
        for (int z = 0; z < 32; z++) {
            int mask = 0;
            for (int x = 0; x < 32; x++) {
                row[x] = 0xBADL;//Stale data of an earlier row must never be read
                if (cells[x + z * 32] == 0) continue;
                mask |= 1 << x;
                row[x] = cells[x + z * 32];
            }
            mesher.putRow(mask, row);
        }
        mesher.finish();
        check(java.util.Arrays.equals(cells, mesher.covered), "merged quads do not cover the same cells with the same data");
        return mesher.quads;
    }

    private static void rowMerging() {
        var random = new Random(7);
        long[] cells = new long[32 * 32];
        java.util.Arrays.fill(cells, 5);
        int ocean = mesh(cells);
        check(ocean == 4, "a full ocean layer meshed to " + ocean + " quads");
        long unmerged = 0, merged = 0;
        int layers = 200_000;
        for (int layer = 0; layer < layers; layer++) {
            int kinds = 1 + random.nextInt(3);
            float density = random.nextFloat();
            boolean blocky = random.nextBoolean();
            for (int i = 0; i < cells.length; i++) {
                if (blocky && (i & 3) != 0) cells[i] = cells[i - 1];
                else if (blocky && (i >> 5 & 3) != 0) cells[i] = cells[i - 32];
                else cells[i] = random.nextFloat() < density ? 1 + random.nextInt(kinds) : 0;
                if (cells[i] != 0) unmerged++;
            }
            merged += mesh(cells);
        }
        check(merged < unmerged, "nothing merged");
        System.out.println("OK: " + layers + " fluid layers covered identically, full ocean layer " + ocean + " quads instead of 1024");
    }

    // ---- meshes waiting on models ----

    private static void waitList() throws Exception {
        final int ids = 64, tasksPerId = 200, parkers = 6;
        for (int round = 0; round < 200; round++) {
            var published = new AtomicIntegerArray(ids);
            var list = new ModelWaitList<Integer>(id -> published.get(id) != 0);
            var ran = new AtomicIntegerArray(ids * tasksPerId);
            var start = new CountDownLatch(1);
            var threads = new ArrayList<Thread>();
            for (int p = 0; p < parkers; p++) {
                int parker = p;
                threads.add(new Thread(() -> {
                    await(start);
                    for (int task = parker; task < ids * tasksPerId; task += parkers) {
                        if (!list.park(task % ids, task)) ran.incrementAndGet(task);
                    }
                }));
            }
            var order = new Random(round).ints(0, ids).distinct().limit(ids).toArray();
            threads.add(new Thread(() -> {
                await(start);
                for (int id : order) {
                    published.set(id, 1);
                    list.wake(id, ran::incrementAndGet);
                }
            }));
            threads.forEach(Thread::start);
            start.countDown();
            for (var thread : threads) thread.join();
            check(list.size() == 0, list.size() + " tasks still parked although every model is published");
            for (int task = 0; task < ran.length(); task++) {
                check(ran.get(task) == 1, "task " + task + " ran " + ran.get(task) + " times");
            }
        }

        //Shutdown: every task comes back exactly once, whether woken, released by close, or refused
        for (int round = 0; round < 200; round++) {
            var list = new ModelWaitList<Integer>(id -> false);
            var out = new ConcurrentLinkedQueue<Integer>();
            var parker = new Thread(() -> {
                for (int task = 0; task < 2000; task++) if (!list.park(task % ids, task)) out.add(task);
            });
            var waker = new Thread(() -> {
                for (int i = 0; i < 500; i++) list.wake(i % ids, out::add);
            });
            parker.start();
            waker.start();
            list.close(out::add);
            parker.join();
            waker.join();
            check(out.size() == 2000 && out.stream().distinct().count() == 2000 && list.size() == 0,
                    "tasks lost or duplicated by close: " + out.size());
        }
        System.out.println("OK: no parked mesh lost or run twice (publish and shutdown races)");
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            throw new RuntimeException(e);
        }
    }

    // ---- semaphore ----

    private static void semaphore() throws Exception {
        //Every public permit operation must be overridden, or it silently works on the empty superclass semaphore
        for (var method : Semaphore.class.getMethods()) {
            if (method.getDeclaringClass() != Semaphore.class) continue;
            String name = method.getName();
            if (!name.contains("cquire") && !name.equals("release") && !name.contains("Permits")) continue;
            check(SemaphoreBlockImpersonator.class.getMethod(name, method.getParameterTypes()).getDeclaringClass()
                    == SemaphoreBlockImpersonator.class, method + " is not forwarded");
        }

        var block = new MultiThreadPrioritySemaphore(() -> 1).createBlock();
        Semaphore semaphore = new SemaphoreBlockImpersonator(block);
        semaphore.release();
        semaphore.release(4);
        check(semaphore.availablePermits() == 5, "release");
        semaphore.acquire();
        semaphore.acquireUninterruptibly();
        semaphore.acquire(2);
        check(semaphore.availablePermits() == 1, "acquire");
        check(!semaphore.tryAcquire(2) && semaphore.availablePermits() == 1, "tryAcquire(2) must be all or nothing");
        check(semaphore.tryAcquire() && !semaphore.tryAcquire(), "tryAcquire");
        long before = System.nanoTime();
        check(!semaphore.tryAcquire(20, TimeUnit.MILLISECONDS) && System.nanoTime() - before >= 20_000_000L, "timed tryAcquire");
        semaphore.release(3);
        check(semaphore.tryAcquire(2, 1, TimeUnit.SECONDS) && semaphore.drainPermits() == 1 && semaphore.drainPermits() == 0, "drain");

        //A consumer blocked in acquire() is woken by the no-argument release()
        var consumed = new AtomicInteger();
        var consumer = new Thread(() -> {
            for (int i = 0; i < 20_000; i++) {
                semaphore.acquireUninterruptibly();
                consumed.incrementAndGet();
            }
        });
        consumer.setDaemon(true);
        consumer.start();
        for (int i = 0; i < 20_000; i++) semaphore.release();
        consumer.join(20_000);
        check(consumed.get() == 20_000, "consumer got " + consumed.get() + " of 20000 permits");
        System.out.println("OK: semaphore impersonator forwards every permit operation");
        System.exit(0);
    }
}
