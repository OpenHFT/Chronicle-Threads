/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.threads;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MilliPauserAsyncDeadlineTest extends ThreadsTestCommon {
    @Test
    void maximumDelayRemainsPendingUntilReset() {
        MilliPauser pauser = new MilliPauser(Long.MAX_VALUE);
        pauser.asyncPause();
        assertTrue(pauser.asyncPausing());
        pauser.reset();
        assertFalse(pauser.asyncPausing());
    }

    @Test
    void nonpositiveDelaysExpireImmediately() {
        MilliPauser pauser = new MilliPauser(0);
        pauser.asyncPause();
        assertFalse(pauser.asyncPausing());
        pauser.pauseTimeMS(Long.MIN_VALUE).asyncPause();
        assertFalse(pauser.asyncPausing());
    }
}
