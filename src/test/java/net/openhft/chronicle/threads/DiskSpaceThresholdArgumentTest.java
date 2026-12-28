/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.threads;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class DiskSpaceThresholdArgumentTest {
    @Test
    void invalidPercentagePreservesThePreviousSetting() {
        DiskSpaceMonitor monitor = DiskSpaceMonitor.INSTANCE;
        int initial = monitor.getThresholdPercentage();
        try {
            monitor.setThresholdPercentage(17);
            for (int value : new int[]{-1, 101, Integer.MIN_VALUE, Integer.MAX_VALUE}) {
                assertThrows(IllegalArgumentException.class, () -> monitor.setThresholdPercentage(value));
                assertEquals(17, monitor.getThresholdPercentage());
            }
        } finally {
            monitor.setThresholdPercentage(initial);
        }
    }

    @Test
    void acceptsBothPercentageEndpoints() {
        DiskSpaceMonitor monitor = DiskSpaceMonitor.INSTANCE;
        int initial = monitor.getThresholdPercentage();
        try {
            for (int value : new int[]{0, 100}) {
                monitor.setThresholdPercentage(value);
                assertEquals(value, monitor.getThresholdPercentage());
            }
        } finally {
            monitor.setThresholdPercentage(initial);
        }
    }
}
