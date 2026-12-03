/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.threads;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pins the pauser behaviour that the Javadoc, README.adoc and systemProperties.adoc describe, so the
 * documentation and the implementation stay in step.
 */
class PauserDocumentedBehaviourTest extends ThreadsTestCommon {

    /**
     * {@code minBusy} is a count of {@code pause()} calls, not a time: the first {@code minBusy - 1} calls spin,
     * and 0 or 1 yield on the first call.
     */
    @Test
    void yieldingMinBusyCountsCallsAndSpinsMinBusyMinusOne() {
        assertEquals(0, spinsBeforeFirstYield(0));
        assertEquals(0, spinsBeforeFirstYield(1));
        assertEquals(1, spinsBeforeFirstYield(2));
        assertEquals(2, spinsBeforeFirstYield(3));
        assertEquals(999, spinsBeforeFirstYield(1000));
    }

    private static int spinsBeforeFirstYield(int minBusy) {
        CountingYieldingPauser pauser = new CountingYieldingPauser(minBusy);
        int calls = 0;
        while (pauser.yields == 0 && calls < Math.max(1, minBusy)) {
            pauser.pause();
            calls++;
        }
        assertEquals(1, pauser.yields, "The pauser should yield by its configured call count");
        return calls - 1;
    }

    /**
     * sleepy() yields for 50 us from the first pause, then sleeps from 0.5 ms up to 20 ms.
     */
    @Test
    void sleepyYieldsFor50usThenSleepsFromHalfAMillisecondTo20ms() {
        LongPauser sleepy = (LongPauser) Pauser.sleepy();
        assertEquals(0, nanos(sleepy, "minBusyNS"));
        assertEquals(TimeUnit.MICROSECONDS.toNanos(50), nanos(sleepy, "minYieldNS"));
        assertEquals(TimeUnit.MICROSECONDS.toNanos(500), nanos(sleepy, "minPauseTimeNS"));
        assertEquals(TimeUnit.MILLISECONDS.toNanos(20), nanos(sleepy, "maxPauseTimeNS"));
    }

    /**
     * Check the selected factory settings without relying on elapsed wall time.
     */
    @Test
    void balancedUsesConfiguredBusyPeriodAndDefaultSleepBounds() {
        LongPauser balanced = (LongPauser) Pauser.balanced();
        if (Runtime.getRuntime().availableProcessors() < Pauser.MIN_PROCESSORS) {
            assertEquals(0, nanos(balanced, "minBusyNS"));
            assertEquals(TimeUnit.MICROSECONDS.toNanos(50), nanos(balanced, "minYieldNS"));
            assertEquals(TimeUnit.MICROSECONDS.toNanos(500), nanos(balanced, "minPauseTimeNS"));
            assertEquals(TimeUnit.MILLISECONDS.toNanos(20), nanos(balanced, "maxPauseTimeNS"));
            return;
        }
        assertEquals(TimeUnit.MICROSECONDS.toNanos(Pauser.MIN_BUSY), nanos(balanced, "minBusyNS"));
        assertEquals(TimeUnit.MICROSECONDS.toNanos(800), nanos(balanced, "minYieldNS"));
        assertEquals(TimeUnit.MICROSECONDS.toNanos(200), nanos(balanced, "minPauseTimeNS"));
        assertEquals(TimeUnit.MILLISECONDS.toNanos(20), nanos(balanced, "maxPauseTimeNS"));
    }

    /**
     * PauserMode.yielding hands out a new, stateful pauser on every get(); one user's reset() puts a shared
     * instance back into its spin phase.
     */
    @Test
    void yieldingPauserIsStatefulAndNotShareable() {
        assertNotSame(PauserMode.yielding.get(), PauserMode.yielding.get());

        CountingYieldingPauser pauser = new CountingYieldingPauser(3);
        pauser.pause();
        pauser.pause();
        assertEquals(0, pauser.yields);
        pauser.pause();
        assertEquals(1, pauser.yields);
        pauser.reset(); // e.g. another thread sharing the pauser found work
        pauser.pause();
        assertEquals(1, pauser.yields, "reset() puts the pauser back into the spin phase");
    }

    /**
     * pauser.minProcessors: fewer than this many processors gives sleepy(); fewer than twice this many gives
     * balanced() for busy(), timedBusy() and yielding().
     */
    @Test
    void minProcessorsThresholds() {
        int procs = Runtime.getRuntime().availableProcessors();
        TimingPauser timedBusy = Pauser.timedBusy();
        if (procs < 2 * Pauser.MIN_PROCESSORS) {
            long yieldMicros = procs < Pauser.MIN_PROCESSORS ? 50 : 800;
            assertEquals(TimeUnit.MICROSECONDS.toNanos(yieldMicros), nanos((LongPauser) timedBusy, "minYieldNS"));
        } else {
            assertTrue(timedBusy instanceof BusyTimedPauser);
        }
    }

    private static long nanos(LongPauser pauser, String name) {
        try {
            Field field = LongPauser.class.getDeclaredField(name);
            field.setAccessible(true);
            return field.getLong(pauser);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    static final class CountingYieldingPauser extends YieldingPauser {
        int yields;

        CountingYieldingPauser(int minBusy) {
            super(minBusy);
        }

        @Override
        void yield0() {
            yields++;
            super.yield0();
        }
    }
}
