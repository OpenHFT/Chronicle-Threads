/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.threads;

import org.junit.jupiter.api.Test;

import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LongAsyncIntervalTest {
    private static class ClockedPauser extends LongPauser {
        long now;

        ClockedPauser(long min, long max) {
            super(0, 0, min, max, NANOSECONDS);
        }

        @Override
        long nanoTime() {
            return now;
        }
    }

    @Test
    void shortWaitEndsAtItsExactBoundaryAcrossClockWrap() {
        ClockedPauser pauser = new ClockedPauser(8, 8);
        pauser.now = Long.MAX_VALUE - 3;
        pauser.asyncPause();
        assertTrue(pauser.asyncPausing());
        pauser.now += 7;
        assertTrue(pauser.asyncPausing());
        pauser.now++;
        assertFalse(pauser.asyncPausing());
    }

    @Test
    void maximumDurationUsesElapsedTimeAndResetClearsIt() {
        ClockedPauser pauser = new ClockedPauser(Long.MAX_VALUE, Long.MAX_VALUE);
        pauser.now = -50;
        assertFalse(pauser.asyncPausing());
        pauser.asyncPause();
        pauser.now += Long.MAX_VALUE - 1;
        assertTrue(pauser.asyncPausing());
        pauser.now++;
        assertFalse(pauser.asyncPausing());
        pauser.reset();
        pauser.now = -100;
        assertFalse(pauser.asyncPausing());
    }

    @Test
    void growingANearMaximumPauseRetainsTheConfiguredCap() {
        long maximum = Long.MAX_VALUE - 2;
        ClockedPauser pauser = new ClockedPauser(maximum - 5, maximum);
        pauser.asyncPause();
        pauser.now = 100;
        pauser.asyncPause();
        pauser.now += maximum - 1;
        assertTrue(pauser.asyncPausing());
        pauser.now++;
        assertFalse(pauser.asyncPausing());
    }

    @Test
    void ordinaryBackoffStillGrowsAndStopsAtItsConfiguredMaximum() {
        ClockedPauser pauser = new ClockedPauser(5, 1000);
        pauser.asyncPause();
        pauser.now = 5;
        assertFalse(pauser.asyncPausing());
        pauser.asyncPause();
        pauser.now += 999;
        assertTrue(pauser.asyncPausing());
        pauser.now++;
        assertFalse(pauser.asyncPausing());
    }

    @Test
    void zeroDurationCompletesImmediately() {
        ClockedPauser pauser = new ClockedPauser(0, 0);
        pauser.asyncPause();
        assertFalse(pauser.asyncPausing());
    }

    @Test
    void deadlineLandingOnZeroStillPauses() {
        ClockedPauser shortPause = new ClockedPauser(8, 8);
        shortPause.now = -8;
        shortPause.asyncPause();
        assertTrue(shortPause.asyncPausing());
        shortPause.reset();
        assertFalse(shortPause.asyncPausing());

        ClockedPauser maxPause = new ClockedPauser(Long.MAX_VALUE, Long.MAX_VALUE);
        maxPause.now = -Long.MAX_VALUE;
        maxPause.asyncPause();
        assertTrue(maxPause.asyncPausing());
        maxPause.reset();
        assertFalse(maxPause.asyncPausing());
    }

    @Test
    void shortPauseWrappingOntoZeroEndsAtExactConfiguredDuration() {
        ClockedPauser pauser = new ClockedPauser(8, 8);
        pauser.now = -8L;
        pauser.asyncPause();
        assertTrue(pauser.asyncPausing(), "Must pause at t = -8");

        pauser.now += 7L;
        assertTrue(pauser.asyncPausing(), "Must still pause 1 ns before deadline");

        pauser.now++;
        assertFalse(pauser.asyncPausing(),
                "8 ns asyncPause started at nanoTime=-8 must finish at nanoTime=0 (8 ns elapsed)");
    }

    @Test
    void maxDurationPauseWrappingOntoZeroDoesNotExpireBeforeConfiguredDuration() {
        ClockedPauser pauser = new ClockedPauser(Long.MAX_VALUE, Long.MAX_VALUE);
        pauser.now = -Long.MAX_VALUE;
        pauser.asyncPause();
        assertTrue(pauser.asyncPausing(), "Must pause at start");

        pauser.now += Long.MAX_VALUE - 1L;
        assertTrue(pauser.asyncPausing(),
                "Long.MAX_VALUE asyncPause started at -Long.MAX_VALUE must remain active 1 ns before deadline");

        pauser.now++;
        assertFalse(pauser.asyncPausing(), "Must expire at exact Long.MAX_VALUE elapsed");
    }
}
