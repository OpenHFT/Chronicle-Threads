/*
 * Copyright 2013-2026 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.threads;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
}
