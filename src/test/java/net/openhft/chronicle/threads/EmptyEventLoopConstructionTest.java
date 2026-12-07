/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.threads;

import net.openhft.chronicle.core.threads.HandlerPriority;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.EnumSet;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies that an initially empty {@link VanillaEventLoop} or {@link EventGroup}
 * can be constructed with an empty non-{@link EnumSet} priority collection.
 */
class EmptyEventLoopConstructionTest extends ThreadsTestCommon {

    @Test
    void vanillaEventLoopAllowsEmptyPrioritySet() {
        try (VanillaEventLoop loop = new VanillaEventLoop(
                null,
                "empty-vanilla-loop",
                Pauser.millis(1),
                1L,
                true,
                "none",
                Collections.emptySet())) {
            assertFalse(loop.isClosed());
            assertFalse(loop.isAlive());
        }
    }

    @Test
    @SuppressWarnings("deprecation")
    void eventGroupAllowsEmptyPrioritySet() {
        try (EventGroup group = new EventGroup(
                true,
                Pauser.millis(1),
                null,
                "none",
                "none",
                "empty-event-group",
                0,
                "none",
                () -> Pauser.millis(1),
                Collections.emptySet(),
                () -> Pauser.millis(1))) {
            assertFalse(group.isClosed());
            assertFalse(group.isAlive());
        }
    }

    @Test
    void vanillaEventLoopWithEnumSetNoneOfRemainsConstructible() {
        try (VanillaEventLoop loop = new VanillaEventLoop(
                null,
                "empty-enumset-loop",
                Pauser.millis(1),
                1L,
                true,
                "none",
                EnumSet.noneOf(HandlerPriority.class))) {
            assertFalse(loop.isClosed());
        }
    }
}
