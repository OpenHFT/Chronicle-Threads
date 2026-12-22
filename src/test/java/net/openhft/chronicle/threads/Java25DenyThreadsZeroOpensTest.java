/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.threads;

import net.openhft.chronicle.core.Jvm;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class Java25DenyThreadsZeroOpensTest {

    @Test
    void unparkAndInterruptWorkOnAcquiredExecutorsWithoutAddOpens() throws Exception {
        ExecutorService single = Threads.acquireExecutorService("zero-opens-single", 1, true);
        try {
            CountDownLatch parked = new CountDownLatch(1);
            CountDownLatch woke = new CountDownLatch(1);
            single.execute(() -> {
                parked.countDown();
                LockSupport.parkNanos(TimeUnit.SECONDS.toNanos(5));
                woke.countDown();
            });
            assertTrue(parked.await(2, TimeUnit.SECONDS));
            Thread.sleep(30);
            Threads.unpark(single);
            assertTrue(woke.await(1, TimeUnit.SECONDS), "Threads.unpark should wake parked worker without --add-opens");

            CountDownLatch sleeping = new CountDownLatch(1);
            CountDownLatch interrupted = new CountDownLatch(1);
            single.execute(() -> {
                sleeping.countDown();
                try {
                    Thread.sleep(5_000);
                } catch (InterruptedException e) {
                    interrupted.countDown();
                }
            });
            assertTrue(sleeping.await(2, TimeUnit.SECONDS));
            Thread.sleep(30);
            Threads.interrupt(single);
            assertTrue(interrupted.await(1, TimeUnit.SECONDS), "Threads.interrupt should interrupt worker without --add-opens");
        } finally {
            single.shutdownNow();
        }
    }

    @Test
    void forEachThreadVisitsNamedThreadFactoryPoolWithoutReflection() throws Exception {
        NamedThreadFactory factory = new NamedThreadFactory("zero-opens-pool", true);
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(), factory);
        try {
            CountDownLatch started = new CountDownLatch(1);
            pool.execute(started::countDown);
            assertTrue(started.await(2, TimeUnit.SECONDS));
            AtomicInteger visited = new AtomicInteger();
            Threads.forEachThread(pool, t -> {
                if (t.getName().contains("zero-opens-pool"))
                    visited.incrementAndGet();
            });
            assertEquals(1, visited.get());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void interruptDoesNotReachAnotherPoolWithTheSameFactory() throws Exception {
        NamedThreadFactory factory = new NamedThreadFactory("shared-factory", true);
        ThreadPoolExecutor first = new ThreadPoolExecutor(
                1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(), factory);
        ThreadPoolExecutor second = new ThreadPoolExecutor(
                1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(), factory);
        try {
            CountDownLatch started = new CountDownLatch(2);
            CountDownLatch firstInterrupted = new CountDownLatch(1);
            CountDownLatch secondInterrupted = new CountDownLatch(1);
            first.execute(() -> sleepUntilInterrupted(started, firstInterrupted));
            second.execute(() -> sleepUntilInterrupted(started, secondInterrupted));
            assertTrue(started.await(2, TimeUnit.SECONDS));

            Threads.interrupt(first);

            assertFalse(secondInterrupted.await(500, TimeUnit.MILLISECONDS), "a task of the other pool was interrupted");
            // Without --add-opens it is not known which of the threads belong to the first pool, so none is interrupted.
            if (canReadWorkers(first))
                assertTrue(firstInterrupted.await(1, TimeUnit.SECONDS), "the task of the given pool was not interrupted");
        } finally {
            first.shutdownNow();
            second.shutdownNow();
        }
    }

    @Test
    void threadsOfAnotherPoolAreNotVisitedWhenAWorkerIsReplaced() throws Exception {
        NamedThreadFactory factory = new NamedThreadFactory("replaced-worker", true);
        ReplacingPool pool = new ReplacingPool(factory);
        ThreadPoolExecutor other = new ThreadPoolExecutor(
                1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(), factory);
        try {
            other.prestartAllCoreThreads();
            List<Thread> visited = new ArrayList<>();

            boolean found = Threads.forEachThreadOfUnsharedFactory(pool, visited::add);

            // The factory has one live thread and the pool had one worker each time it was asked, but not the same one.
            assertEquals(Collections.emptyList(), visited, "the thread of the other pool was visited");
            assertFalse(found);
        } finally {
            pool.shutdownNow();
            other.shutdownNow();
        }
    }

    /** Has one worker whenever its size is read, and none otherwise, so the worker is a new one every time. */
    private static class ReplacingPool extends ThreadPoolExecutor {
        ReplacingPool(NamedThreadFactory factory) {
            super(0, 1, 0L, TimeUnit.MILLISECONDS, new SynchronousQueue<>(), factory);
        }

        @Override
        public int getPoolSize() {
            CompletableFuture<Thread> worker = new CompletableFuture<>();
            CountDownLatch done = new CountDownLatch(1);
            execute(() -> {
                worker.complete(Thread.currentThread());
                try {
                    done.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            Thread thread = worker.join();
            int size = super.getPoolSize();
            done.countDown();
            try {
                thread.join();
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
            return size;
        }
    }

    private static boolean canReadWorkers(ThreadPoolExecutor pool) {
        try {
            return Jvm.getValue(pool, "workers") != null;
        } catch (AssertionError e) {
            return false;
        }
    }

    private static void sleepUntilInterrupted(CountDownLatch started, CountDownLatch interrupted) {
        started.countDown();
        try {
            Thread.sleep(30_000);
        } catch (InterruptedException e) {
            interrupted.countDown();
        }
    }

    @Test
    void shutdownStopsPoolWithForeignThreadFactory() throws Exception {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(), r -> new Thread(r));
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        pool.execute(() -> {
            started.countDown();
            try {
                Thread.sleep(30_000);
            } catch (InterruptedException e) {
                interrupted.countDown();
            }
        });
        assertTrue(started.await(2, TimeUnit.SECONDS));

        Threads.shutdown(pool);

        assertTrue(interrupted.await(1, TimeUnit.SECONDS), "Threads.shutdown should interrupt the worker without --add-opens");
        assertTrue(pool.awaitTermination(1, TimeUnit.SECONDS));
    }
}
