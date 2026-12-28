/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.threads;

import net.openhft.chronicle.core.threads.HandlerPriority;
import net.openhft.chronicle.core.threads.InvalidEventHandlerException;
import org.junit.jupiter.api.Test;

import java.util.EnumSet;

import static org.junit.jupiter.api.Assertions.*;

class TimedEventHandlerTest extends ThreadsTestCommon {

    @Test
    void negativeAndZeroAreBothEligibleAgainButOnlyNegativeSignalsWork() throws Exception {
        Timer timer = new Timer(-1, 0, 2, Long.MIN_VALUE, 1);
        timer.now = -10;
        assertTrue(timer.action());
        assertFalse(timer.action());
        assertFalse(timer.action());
        assertEquals(3, timer.calls);

        timer.now += 1_999;
        assertFalse(timer.action());
        assertEquals(3, timer.calls);
        timer.now++;
        assertTrue(timer.action());
        assertFalse(timer.action());
        assertFalse(timer.action());
        assertEquals(5, timer.calls);
    }

    @Test
    void aLatePollRunsOnceAndRearmsFromItsOwnStart() throws Exception {
        Timer timer = new Timer(1, 2, -1);
        assertFalse(timer.action());
        timer.now = 100_000;
        assertFalse(timer.action());
        assertEquals(2, timer.calls);
        timer.now += 1_999;
        assertFalse(timer.action());
        timer.now++;
        assertTrue(timer.action());
        assertEquals(3, timer.calls);
    }

    @Test
    void workInsideTheCallbackCountsTowardsTheDelay() throws Exception {
        Timer timer = new Timer(1, -1);
        timer.costNS = 999;
        assertFalse(timer.action());
        assertFalse(timer.action());
        assertEquals(1, timer.calls);
        timer.now++;
        assertTrue(timer.action());
        assertEquals(3, timer.samples);
    }

    @Test
    void saturatedDelayIsEligibleExactlyAtTheWrappedDeadline() throws Exception {
        Timer timer = new Timer(Long.MAX_VALUE, -1, 0);
        timer.now = Long.MAX_VALUE - 11;
        assertFalse(timer.action());
        timer.now += Long.MAX_VALUE - 1;
        assertFalse(timer.action());
        assertEquals(1, timer.calls);
        timer.now++;
        assertTrue(timer.action());
        assertFalse(timer.action());
        assertEquals(3, timer.calls);
    }

    @Test
    void oneHandlerCannotRearmAnother() throws Exception {
        Timer waiting = new Timer(1, -1);
        Timer ready = new Timer(0, -1);
        assertFalse(waiting.action());
        assertFalse(ready.action());
        assertTrue(ready.action());
        assertFalse(waiting.action());
        assertEquals(1, waiting.calls);
        waiting.now = 1_000;
        assertTrue(waiting.action());
    }

    @Test
    void onlyTheRemovalExceptionDeregistersThisTimer() {
        Timer timer = new Timer(-1, 0);
        assertEquals(HandlerPriority.TIMER, timer.priority());
        try (VanillaEventLoop loop = new VanillaEventLoop(null, "timer", Pauser.millis(1),
                1, true, "none", EnumSet.of(HandlerPriority.TIMER))) {
            // Drive the real timer dispatch synchronously, without starting a worker.
            loop.addHandler(timer);
            loop.loopStartedAllHandlers();
            loop.runTimerHandlers();
            assertEquals(1, loop.handlerCount());
            loop.runTimerHandlers();
            assertEquals(1, loop.handlerCount());
            loop.runTimerHandlers();
            assertEquals(0, loop.handlerCount());
            loop.runTimerHandlers();
            assertEquals(3, timer.calls);
        }
    }

    private static final class Timer extends TimedEventHandler {
        private final long[] delays;
        private long now;
        private long costNS;
        private int calls;
        private int samples;

        Timer(long... delays) {
            this.delays = delays;
        }

        @Override
        long nanoTime() {
            samples++;
            return now;
        }

        @Override
        protected long timedAction() throws InvalidEventHandlerException {
            now += costNS;
            int index = calls++;
            if (index == delays.length)
                throw InvalidEventHandlerException.reusable();
            return delays[index];
        }
    }
}
