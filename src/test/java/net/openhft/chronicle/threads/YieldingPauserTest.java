/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.threads;

import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.*;

class YieldingPauserTest extends ThreadsTestCommon {

    // Elapsed wall time also includes descheduling, GC and exception construction.
    // A controlled clock checks the 100 ms contract exactly, including its strict boundary.
    @Test
    void pause() throws TimeoutException {
        ControlledPauser pauser = new ControlledPauser(0);
        pauser.pause(100, TimeUnit.MILLISECONDS);
        pauser.now += TimeUnit.MILLISECONDS.toNanos(100);
        pauser.pause(100, TimeUnit.MILLISECONDS);
        pauser.now++;
        assertThrows(TimeoutException.class, () -> pauser.pause(100, TimeUnit.MILLISECONDS));
    }

    @Test
    void resetStartsAnotherFullDeadline() throws TimeoutException {
        ControlledPauser pauser = new ControlledPauser(0);
        pauser.pause(100, TimeUnit.MILLISECONDS);
        pauser.now += TimeUnit.MILLISECONDS.toNanos(100) + 1;
        assertThrows(TimeoutException.class, () -> pauser.pause(100, TimeUnit.MILLISECONDS));
        pauser.reset();
        pauser.pause(100, TimeUnit.MILLISECONDS);
        pauser.now += TimeUnit.MILLISECONDS.toNanos(100);
        pauser.pause(100, TimeUnit.MILLISECONDS);
        pauser.now++;
        assertThrows(TimeoutException.class, () -> pauser.pause(100, TimeUnit.MILLISECONDS));
    }

    @Test
    void busyCallsStartTheDeadlineBeforeYielding() throws TimeoutException {
        ControlledPauser pauser = new ControlledPauser(3);
        pauser.pause(100, TimeUnit.MILLISECONDS);
        pauser.now += TimeUnit.MILLISECONDS.toNanos(100) + 1;
        pauser.pause(100, TimeUnit.MILLISECONDS);
        assertEquals(0, pauser.yields);
        assertThrows(TimeoutException.class, () -> pauser.pause(100, TimeUnit.MILLISECONDS));
        assertEquals(1, pauser.yields);
    }

    @Test
    void timeSpentYieldingCountsTowardsDeadline() {
        ControlledPauser pauser = new ControlledPauser(0);
        pauser.yieldNanos = TimeUnit.MILLISECONDS.toNanos(100) + 1;
        assertThrows(TimeoutException.class, () -> pauser.pause(100, TimeUnit.MILLISECONDS));
        assertEquals(1, pauser.yields);
    }

    @Test
    void productionClockExpires() {
        YieldingPauser pauser = new YieldingPauser(0);
        // A negative limit must expire on the first yielding call for a monotonic clock.
        // This covers the production clock implementation without a scheduler deadline.
        assertThrows(TimeoutException.class, () -> pauser.pause(-1, TimeUnit.NANOSECONDS));
    }

    private static final class ControlledPauser extends YieldingPauser {
        private long now = TimeUnit.SECONDS.toNanos(1);
        private long yieldNanos;
        private int yields;

        ControlledPauser(int minBusy) {
            super(minBusy);
        }

        @Override
        long nanoTime() {
            return now;
        }

        @Override
        void yield0() {
            yields++;
            now += yieldNanos;
        }
    }

    @Test
    void pauseWallClock() {
        final long testTimeoutNs = 100_000_000;
        final long pauseTimeoutNs = 10_000;
        final long toleranceNs = 2_000;

        final YieldingPauser tp = new YieldingPauser(0);

        for (int i = 0; i < 10; i++) {
            // The pauser starts its timeout clock somewhere inside the first call
            final long startNs = System.nanoTime();
            boolean timedOut = pauseTimesOut(tp, pauseTimeoutNs);
            final long firstCallEndNs = System.nanoTime();

            // Start of the last call that did not time out. That call read the clock after this point and saw
            // no timeout, so the timeout cannot have expired before it.
            long lastOkStartNs = startNs;
            while (!timedOut) {
                final long callStartNs = System.nanoTime();
                timedOut = pauseTimesOut(tp, pauseTimeoutNs);
                if (!timedOut) {
                    lastOkStartNs = callStartNs;
                    // This call started this long after the timeout clock and still did not time out, so the
                    // pauser is broken. A stall cannot trigger this, as it would make the call time out instead.
                    if (callStartNs - firstCallEndNs > pauseTimeoutNs + testTimeoutNs)
                        fail("Pauser did not time out within " + (callStartNs - firstCallEndNs) + " ns");
                }
            }
            final long endNs = System.nanoTime();
            final long elapsedNs = endNs - startNs;

            // The timing uncertainty is the sum of:
            //   setupGapNs - because we are not sure exactly when the timeout clock was started
            //   finalGapNs - because the timeout may have expired this long before we detected it
            //   toleranceNs - accounts for rounding errors, timing jitter etc.
            // A stall (GC, OS etc.) in either gap is measured, so it widens the window.
            final long setupGapNs = firstCallEndNs - startNs;
            final long finalGapNs = endNs - lastOkStartNs;
            final long delta = (toleranceNs + setupGapNs + finalGapNs) / 2;
            assertEquals(pauseTimeoutNs + delta, elapsedNs, delta,
                    () -> "elapsed " + elapsedNs + " ns, expected " + pauseTimeoutNs
                            + " ns, setup gap " + setupGapNs + " ns, final gap " + finalGapNs + " ns");
            tp.reset();
        }
    }

    private static boolean pauseTimesOut(TimingPauser pauser, long timeoutNs) {
        try {
            pauser.pause(timeoutNs, TimeUnit.NANOSECONDS);
            return false;
        } catch (TimeoutException e) {
            return true;
        }
    }
}
