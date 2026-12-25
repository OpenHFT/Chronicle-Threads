/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.threads;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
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
    void serializedFieldLayoutRemainsCompatible() {
        List<String> nonTransientFields = new ArrayList<>();
        for (Field field : LongPauser.class.getDeclaredFields()) {
            int modifiers = field.getModifiers();
            if (!field.isSynthetic() && !Modifier.isStatic(modifiers) && !Modifier.isTransient(modifiers))
                nonTransientFields.add(field.getName());
        }
        assertEquals(Arrays.asList(
                "minPauseTimeNS",
                "maxPauseTimeNS",
                "pausing",
                "minBusyNS",
                "minYieldNS",
                "firstPauseNS",
                "pauseTimeNS",
                "timePaused",
                "countPaused",
                "yieldStart",
                "pauseUntilNS"
        ), nonTransientFields);
    }
}
