/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.threads;

import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

class MilliPauserSaturationTest extends ThreadsTestCommon {
    private static final class RecordingPauser extends MilliPauser {
        long requestedNanos;

        RecordingPauser(long delay) {
            super(delay);
        }

        @Override
        void parkNanos(long nanos) {
            requestedNanos = nanos;
        }
    }

    @Test
    void exactAndFirstSaturatingMillisecondDelays() {
        long limit = Long.MAX_VALUE / 1_000_000L;
        RecordingPauser pauser = new RecordingPauser(5);
        pauser.pause();
        assertEquals(5_000_000L, pauser.requestedNanos);
        pauser.pause(limit, TimeUnit.MILLISECONDS);
        assertEquals(limit * 1_000_000L, pauser.requestedNanos);
        pauser.pause(limit + 1, TimeUnit.MILLISECONDS);
        assertEquals(Long.MAX_VALUE, pauser.requestedNanos);
        assertEquals(3, pauser.countPaused());
    }

    @Test
    void configuredDelaySaturatesAtTheParkLimit() {
        RecordingPauser pauser = new RecordingPauser(Long.MAX_VALUE);
        pauser.pause();
        assertEquals(Long.MAX_VALUE, pauser.requestedNanos);
        pauser.pause(Long.MAX_VALUE, TimeUnit.DAYS);
        assertEquals(Long.MAX_VALUE, pauser.requestedNanos);
    }

    @Test
    void oversizedNegativeDelayRemainsNonpositive() {
        RecordingPauser pauser = new RecordingPauser(Long.MIN_VALUE);
        pauser.pause();
        assertEquals(Long.MIN_VALUE, pauser.requestedNanos);
    }
}
