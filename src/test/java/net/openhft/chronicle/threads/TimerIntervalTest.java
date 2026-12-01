/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.threads;

import net.openhft.chronicle.core.threads.EventHandler;
import net.openhft.chronicle.core.threads.HandlerPriority;
import org.junit.jupiter.api.Test;
import java.util.EnumSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TimerIntervalTest extends ThreadsTestCommon {
    @Test
    void timedHandlerHonoursDelaysAcrossClockWrap() throws Exception {
        class ClockHandler extends TimedEventHandler {
            long now = Long.MAX_VALUE - 500;
            int calls;
            long nanoTime() { return now; }
            protected long timedAction() { return ++calls == 1 ? 1 : Long.MAX_VALUE; }
        }
        ClockHandler handler = new ClockHandler();
        handler.action();
        handler.now += 999;
        handler.action();
        assertEquals(1, handler.calls);
        handler.now++;
        handler.action();
        assertEquals(2, handler.calls);
        handler.now += 1000;
        handler.action();
        assertEquals(2, handler.calls);
    }

    @Test
    void firstCallWorksWithNegativeClockOrigin() throws Exception {
        class NegativeClockHandler extends TimedEventHandler {
            int calls;
            long nanoTime() { return -10; }
            protected long timedAction() { calls++; return Long.MAX_VALUE; }
        }
        NegativeClockHandler handler = new NegativeClockHandler();
        handler.action();
        handler.action();
        assertEquals(1, handler.calls);
    }

    @Test
    void ordinaryLoopIntervalInvokesTimer() throws Exception {
        CountDownLatch observed = new CountDownLatch(2);
        try (VanillaEventLoop loop = new VanillaEventLoop(null, "ordinary-timer", Pauser.millis(1),
                1, true, "none", EnumSet.of(HandlerPriority.MEDIUM, HandlerPriority.TIMER))) {
            loop.addHandler(() -> false);
            loop.addHandler(new EventHandler() {
                public boolean action() { observed.countDown(); return false; }
                public HandlerPriority priority() { return HandlerPriority.TIMER; }
            });
            loop.start();
            assertTrue(observed.await(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void defaultMediumLoopKeepsTimerPending() throws Exception {
        CountDownLatch polls = new CountDownLatch(10);
        AtomicInteger callbacks = new AtomicInteger();
        try (MediumEventLoop loop = new MediumEventLoop(null, "default-timer", Pauser.millis(1), true, "none") {
            @Override protected void runTimerHandlers() { callbacks.incrementAndGet(); }
        }) {
            loop.addHandler(() -> { polls.countDown(); return false; });
            loop.start();
            assertTrue(polls.await(5, TimeUnit.SECONDS));
            assertEquals(0, callbacks.get());
        }
    }

    @Test
    void largeLoopIntervalKeepsTimerPending() throws Exception {
        CountDownLatch polls = new CountDownLatch(10);
        AtomicInteger callbacks = new AtomicInteger();
        try (VanillaEventLoop loop = new VanillaEventLoop(null, "timer", Pauser.millis(1),
                Long.MAX_VALUE, true, "none", EnumSet.of(HandlerPriority.MEDIUM, HandlerPriority.TIMER))) {
            loop.addHandler(() -> { polls.countDown(); return false; });
            loop.addHandler(new EventHandler() {
                public boolean action() { callbacks.incrementAndGet(); return false; }
                public HandlerPriority priority() { return HandlerPriority.TIMER; }
            });
            loop.start();
            assertTrue(polls.await(5, TimeUnit.SECONDS));
            assertEquals(0, callbacks.get());
        }
    }
}
