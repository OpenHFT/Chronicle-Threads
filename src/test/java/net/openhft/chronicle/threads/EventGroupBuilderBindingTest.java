/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.threads;

import net.openhft.affinity.AffinityLock;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Checks which CPU binding {@link EventGroupBuilder} passes to each loop of the
 * {@link EventGroup} it builds. The groups are built but never started, so no
 * affinity lock is taken.
 */
class EventGroupBuilderBindingTest extends ThreadsTestCommon {

    @Test
    void documentedCoreBindingParsesWithoutReservingACpu() throws ReflectiveOperationException {
        try (EventGroup group = EventGroupBuilder.builder().withBinding("none").build()) {
            String binding = (String) field(field(group, "core"), "binding");
            try (AffinityLock lock = AffinityLock.acquireLock(binding)) {
                assertFalse(lock.isAllocated());
            }
        }
    }

    @Test
    void noBindingsGivesNone() throws ReflectiveOperationException {
        assertBindings(EventGroupBuilder.builder(), "none", "none", "none");
    }

    @Test
    void bindingAnyByDefaultAppliesToEveryLoopWithoutABinding() throws ReflectiveOperationException {
        assertBindings(EventGroupBuilder.builder().bindingAnyByDefault(), "any", "any", "any");
    }

    @Test
    void explicitBindingsOverrideTheDefault() throws ReflectiveOperationException {
        EventGroupBuilder builder = EventGroupBuilder.builder()
                .bindingAnyByDefault()
                .withBinding("none")
                .withReplicationBinding("none");
        assertBindings(builder, "none", "none", "any");

        builder = EventGroupBuilder.builder()
                .bindingAnyByDefault()
                .withConcurrentBinding("none");
        assertBindings(builder, "any", "any", "none");
    }

    @Test
    void bindingNoneByDefaultUndoesBindingAnyByDefault() throws ReflectiveOperationException {
        EventGroupBuilder builder = EventGroupBuilder.builder()
                .bindingAnyByDefault()
                .bindingNoneByDefault();
        assertBindings(builder, "none", "none", "none");
    }

    @Test
    void coreBindingIsNotInheritedByOtherLoops() throws ReflectiveOperationException {
        // the replication and concurrent loops use the default binding, not withBinding
        assertBindings(EventGroupBuilder.builder().withBinding("last"), "last", "none", "none");
        assertBindings(EventGroupBuilder.builder().bindingAnyByDefault().withBinding("last"), "last", "any", "any");
    }

    @Test
    void nullBindingFallsBackToTheDefault() throws ReflectiveOperationException {
        EventGroupBuilder builder = EventGroupBuilder.builder()
                .bindingAnyByDefault()
                .withBinding(null)
                .withReplicationBinding(null)
                .withConcurrentBinding(null);
        assertBindings(builder, "any", "any", "any");
    }

    private static void assertBindings(EventGroupBuilder builder,
                                       String core,
                                       String replication,
                                       String concurrent) throws ReflectiveOperationException {
        try (EventGroup eventGroup = builder.build()) {
            assertEquals(core, field(field(eventGroup, "core"), "binding"), "core binding");
            assertEquals(replication, field(eventGroup, "bindingReplication"), "replication binding");
            assertEquals(concurrent, field(eventGroup, "concBinding"), "concurrent binding");
        }
    }

    private static Object field(Object target, String name) throws ReflectiveOperationException {
        for (Class<?> c = target.getClass(); c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(target);
            } catch (NoSuchFieldException ignored) {
                // try the superclass
            }
        }
        throw new NoSuchFieldException(name);
    }
}
