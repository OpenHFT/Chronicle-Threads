/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.threads;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ThreadPriorityConfigurationTest {
    @Test
    void factoryRejectsInvalidPriorityBeforeAllocatingThreads() {
        assertThrows(IllegalArgumentException.class, () -> new NamedThreadFactory("bad", true, 0));
        assertThrows(IllegalArgumentException.class, () -> new NamedThreadFactory("bad", true, 11));
    }

    @Test
    void acceptsMinimumMaximumAndInheritedPriorities() {
        for (Integer priority : new Integer[]{Thread.MIN_PRIORITY, Thread.MAX_PRIORITY, null}) {
            NamedThreadFactory factory = new NamedThreadFactory("accepted", true, priority);
            Thread thread = factory.newThread(() -> { });
            int expected = priority == null ? Thread.currentThread().getPriority() : priority;
            assertEquals(Math.min(expected, factory.getMaxPriority()), thread.getPriority());
        }
    }
}
