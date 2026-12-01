/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.threads;

import net.openhft.chronicle.core.threads.EventHandler;
import net.openhft.chronicle.core.threads.EventLoop;
import net.openhft.chronicle.core.threads.HandlerPriority;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** Checks the programmatic event-group configuration. */
class EventGroupBuilderArgumentsTest extends ThreadsTestCommon {

    @Test
    void emptyHashSetOfPrioritiesBuildsMonitorOnlyGroup() {
        assertMonitorOnlyGroup(new HashSet<HandlerPriority>());
    }

    @Test
    void emptyCollectionsSetOfPrioritiesBuildsMonitorOnlyGroup() {
        assertMonitorOnlyGroup(Collections.<HandlerPriority>emptySet());
    }

    @Test
    void emptyEnumSetOfPrioritiesBuildsMonitorOnlyGroup() {
        assertMonitorOnlyGroup(EnumSet.noneOf(HandlerPriority.class));
    }

    @Test
    void nonEmptyHashSetOfPrioritiesIsCopied() {
        Set<HandlerPriority> priorities = new HashSet<>();
        priorities.add(HandlerPriority.MEDIUM);
        EventGroupBuilder builder = EventGroup.builder().withName("prio-copy").withPriorities(priorities);
        priorities.add(HandlerPriority.BLOCKING);
        try (EventGroup eg = builder.build()) {
            assertThrows(IllegalStateException.class, () -> eg.addHandler(new Handler(HandlerPriority.BLOCKING)));
            eg.addHandler(new Handler(HandlerPriority.MEDIUM));
        }
    }

    @Test
    void nullPrioritiesRejectedWithMessage() {
        NullPointerException npe = assertThrows(NullPointerException.class,
                () -> EventGroup.builder().withPriorities((Set<HandlerPriority>) null));
        assertEquals("priorities", npe.getMessage());
    }

    @Test
    @SuppressWarnings("deprecation")
    void emptySetInTheDirectConstructorBuildsAMonitorOnlyGroup() {
        for (Set<HandlerPriority> empty : java.util.Arrays.asList(new HashSet<HandlerPriority>(),
                Collections.<HandlerPriority>emptySet(), EnumSet.noneOf(HandlerPriority.class))) {
            try (EventGroup group = new EventGroup(true, Pauser.balanced(), Pauser.balanced(), "none", "none",
                    "direct-empty", 0, "none", Pauser::balanced, empty, Pauser::balanced)) {
                assertMonitorOnly(group);
            }
        }
    }

    @Test
    void negativeConcurrentThreadsNumRejected() {
        IllegalArgumentException iae = assertThrows(IllegalArgumentException.class,
                () -> EventGroup.builder().withConcurrentThreadsNum(-3));
        assertTrue(iae.getMessage().contains("-3"), iae.getMessage());
    }

    @Test
    void zeroConcurrentThreadsNumAcceptedButCannotAddConcurrentHandler() {
        try (EventGroup eg = EventGroup.builder().withName("conc0").withConcurrentThreadsNum(0).build()) {
            assertThrows(IllegalStateException.class,
                    () -> eg.addHandler(new Handler(HandlerPriority.CONCURRENT)));
        }
    }

    @Test
    void positiveConcurrentThreadsNumAcceptsConcurrentHandler() {
        try (EventGroup eg = EventGroup.builder().withName("conc2").withConcurrentThreadsNum(2).build()) {
            eg.addHandler(new Handler(HandlerPriority.CONCURRENT));
        }
    }

    private static void assertMonitorOnlyGroup(Set<HandlerPriority> priorities) {
        EventGroupBuilder builder = EventGroup.builder().withName("monitor-only").withPriorities(priorities);
        try (EventGroup eg = builder.build()) {
            assertMonitorOnly(eg);
        }
    }

    private static void assertMonitorOnly(EventGroup group) {
        assertThrows(IllegalStateException.class, () -> group.addHandler(new Handler(HandlerPriority.MEDIUM)));
        group.addHandler(new Handler(HandlerPriority.MONITOR));
    }

    private static final class Handler implements EventHandler {
        private final HandlerPriority priority;

        Handler(HandlerPriority priority) {
            this.priority = priority;
        }

        @Override
        public boolean action() {
            return false;
        }

        @Override
        public void eventLoop(EventLoop eventLoop) {
        }

        @NotNull
        @Override
        public HandlerPriority priority() {
            return priority;
        }
    }
}
