/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.threads;

import net.openhft.chronicle.core.Jvm;
import net.openhft.chronicle.core.threads.EventHandler;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AdmissionAfterFailureReviewTest {
    @Test
    void healthyHandlerRunsAfterCheckedPauserFailure() throws Exception {
        AtomicInteger creates = new AtomicInteger();
        AtomicInteger rejectedCloses = new AtomicInteger();
        IOException fault = new IOException("first pauser failed");
        CountDownLatch ran = new CountDownLatch(1);
        EventHandler rejected = new TestRejectedHandler(rejectedCloses);
        try (BlockingEventLoop parent = new BlockingEventLoop("parent");
             BlockingEventLoop loop = new BlockingEventLoop(parent, "tested", () -> {
                 if (creates.incrementAndGet() == 1)
                     throw Jvm.rethrow(fault);
                 return Pauser.millis(1);
             })) {
            loop.start();
            assertSame(fault, assertThrows(IOException.class, () -> loop.addHandler(rejected)));
            assertEquals(1, rejectedCloses.get(), "Rejected handler must be closed on checked pauser failure");

            ExecutorService caller = Executors.newSingleThreadExecutor();
            try {
                caller.submit(() -> loop.addHandler(() -> {
                    ran.countDown();
                    return false;
                })).get(2, TimeUnit.SECONDS);
            } finally {
                caller.shutdownNow();
            }
            assertTrue(ran.await(2, TimeUnit.SECONDS), "The next accepted handler must run");
            assertEquals(2, creates.get(), "Pauser factory must be invoked again for the second handler");
        }
        assertEquals(1, rejectedCloses.get(), "Rejected handler must not be closed twice when loop closes");
    }

    private static final class TestRejectedHandler implements EventHandler, AutoCloseable {
        private final AtomicInteger closes;

        TestRejectedHandler(AtomicInteger closes) {
            this.closes = closes;
        }

        @Override
        public boolean action() {
            return false;
        }

        @Override
        public void close() {
            closes.incrementAndGet();
        }
    }
}
