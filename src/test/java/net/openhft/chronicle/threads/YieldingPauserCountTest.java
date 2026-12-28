/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.threads;

import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class YieldingPauserCountTest extends ThreadsTestCommon {

    /**
     * Counts yields instead of calling Thread.yield(), so a test can tell a spin from a yield.
     */
    static final class CountingYieldingPauser extends YieldingPauser {
        int yields;

        CountingYieldingPauser(int minBusy) {
            super(minBusy);
        }

        @Override
        void yield0() {
            yields++;
        }
    }

    @Test
    void spinsForMinBusyMinusOneCallsThenYields() {
        final CountingYieldingPauser pauser = new CountingYieldingPauser(3);
        pauser.pause();
        pauser.pause();
        assertEquals(0, pauser.yields);
        assertEquals(2, pauser.countPaused());
        for (int i = 0; i < 10; i++)
            pauser.pause();
        assertEquals(10, pauser.yields);
        pauser.reset();
        pauser.pause();
        assertEquals(10, pauser.yields);
    }

    @Test
    void zeroMinBusyYieldsAtOnce() {
        final CountingYieldingPauser pauser = new CountingYieldingPauser(0);
        pauser.pause();
        assertEquals(1, pauser.yields);
    }

    @Test
    void pauseKeepsYieldingAfterManyCallsWithoutReset() {
        final CountingYieldingPauser pauser = new CountingYieldingPauser(1000);
        // state after 2^31 - 1 pause() calls without reset()
        pauser.count = Integer.MAX_VALUE;
        for (int i = 0; i < 10; i++)
            pauser.pause();
        assertEquals(10, pauser.yields, "pauser went back to busy-spinning after its count wrapped");
    }

    @Test
    void pauseWithTimeoutKeepsYieldingAndTimesOutAfterManyCallsWithoutReset() throws TimeoutException {
        final CountingYieldingPauser pauser = new CountingYieldingPauser(1000);
        pauser.count = Integer.MAX_VALUE;
        pauser.pause(1, TimeUnit.DAYS);
        assertEquals(1, pauser.yields, "pause(timeout) went back to busy-spinning after its count wrapped");
        assertThrows(TimeoutException.class, () -> pauser.pause(-1, TimeUnit.NANOSECONDS));
    }
}
