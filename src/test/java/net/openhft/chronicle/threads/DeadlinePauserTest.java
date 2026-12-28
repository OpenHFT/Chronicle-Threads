/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.threads;

import net.openhft.chronicle.core.threads.EventLoop;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DeadlinePauserTest extends ThreadsTestCommon {
    @Test
    @Timeout(12)
    void zeroDelayPauserTimesOutAndCanBeReused() {
        EventLoop loop = mock(EventLoop.class, withSettings().stubOnly());
        TimingPauser pauser = Pauser.balancedUpToMillis(0);
        boolean expected = Boolean.getBoolean("expected.yieldAtZero");
        assertEquals(expected, YieldingPauser.YIELD_AT_ZERO, "unexpected YieldingPauser.YIELD_AT_ZERO policy");
        expectException("Timed out waiting for start");
        try (EventGroup group = EventGroup.builder().build()) {
            group.start();
            long start = System.nanoTime();
            TimeoutException failure = assertThrows(TimeoutException.class, () -> group.waitToStart(loop, pauser));
            long millis = (System.nanoTime() - start) / 1_000_000;
            assertTrue(millis >= 1900 && millis < 10000, "two-second startup timeout took " + millis + " ms");
            assertTrue(failure.getCause() instanceof TimeoutException);
            pauser.reset();
            when(loop.isAlive()).thenReturn(false, true);
            group.waitToStart(loop, pauser);
        }
    }
}
