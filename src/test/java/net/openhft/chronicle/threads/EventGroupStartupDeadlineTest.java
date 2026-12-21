/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.threads;

import net.openhft.chronicle.core.threads.EventLoop;
import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class EventGroupStartupDeadlineTest extends ThreadsTestCommon {
    @Test
    void acceptsStartupObservedWhenThePauseTimesOut() throws Exception {
        EventLoop loop = mock(EventLoop.class);
        TimingPauser pauser = mock(TimingPauser.class);
        when(loop.isAlive()).thenReturn(false, true);
        doThrow(new TimeoutException("pause expired")).when(pauser).pause(anyLong(), eq(TimeUnit.MILLISECONDS));
        try (EventGroup group = EventGroup.builder().build()) {
            group.waitToStart(loop, pauser);
        }
        verify(loop, times(2)).isAlive();
        assertEquals(0, countExceptions("Timed out waiting for start"));
    }

    @Test
    void retainsTheTimeoutWhenTheLoopHasNotStarted() throws Exception {
        EventLoop loop = mock(EventLoop.class);
        TimingPauser pauser = mock(TimingPauser.class);
        TimeoutException expired = new TimeoutException("pause expired");
        doThrow(expired).when(pauser).pause(anyLong(), eq(TimeUnit.MILLISECONDS));
        expectException("Timed out waiting for start");
        try (EventGroup group = EventGroup.builder().build()) {
            TimeoutException failure = assertThrows(TimeoutException.class, () -> group.waitToStart(loop, pauser));
            assertSame(expired, failure.getCause());
        }
        verify(loop, times(2)).isAlive();
    }

    @Test
    void doesNotPauseAnAlreadyStartedLoop() {
        EventLoop loop = mock(EventLoop.class);
        TimingPauser pauser = mock(TimingPauser.class);
        when(loop.isAlive()).thenReturn(true);
        try (EventGroup group = EventGroup.builder().build()) {
            group.waitToStart(loop, pauser);
        }
        verifyNoInteractions(pauser);
    }

    @Test
    void realVanillaEventLoopStartingDuringFinalPauseSucceedsOnDeadlineRecheck() throws Exception {
        try (EventGroup group = EventGroup.builder().withName("real-recheck").withDaemon(true).withConcurrentThreadsNum(1).build()) {
            CoreEventLoop core = (CoreEventLoop) net.openhft.chronicle.core.Jvm.getField(EventGroup.class, "core").get(group);
            java.util.concurrent.CountDownLatch checkedOnce = new java.util.concurrent.CountDownLatch(1);
            TimingPauser deadlinePauser = new YieldingPauser(2) {
                @Override
                public void pause(long timeout, TimeUnit timeUnit) throws TimeoutException {
                    core.start();
                    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                    while (!core.isAlive() && System.nanoTime() < end) {
                        Thread.yield();
                    }
                    checkedOnce.countDown();
                    throw new TimeoutException("deadline reached right as real worker started");
                }
            };
            group.waitToStart(core, deadlinePauser);
            assertEquals(0, checkedOnce.getCount());
            assertTrue(core.isAlive());
        }
    }

    @Test
    void failedStartStopsAlreadyStartedSiblingLoopsAndPreservesStartupTimeout() throws Exception {
        expectException("Timed out waiting for start");
        expectException("secondary stop callback failure");
        java.util.concurrent.atomic.AtomicBoolean loopFinishedCalled = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.CountDownLatch repRunning = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch concRunning = new java.util.concurrent.CountDownLatch(1);
        @SuppressWarnings("deprecation")
        EventGroup group = new EventGroup(
                true,
                Pauser.balanced(),
                Pauser.balanced(),
                "none",
                "none",
                "failed-start-cleanup",
                1,
                "none",
                Pauser::balanced,
                java.util.EnumSet.allOf(net.openhft.chronicle.core.threads.HandlerPriority.class),
                Pauser::balanced) {
            @Override
            void waitToStart(EventLoop waitfor, TimingPauser timeoutPauser) {
                if (waitfor == this) {
                    try {
                        assertTrue(repRunning.await(2, TimeUnit.SECONDS), "replication sibling must be running");
                        assertTrue(concRunning.await(2, TimeUnit.SECONDS), "concurrent sibling must be running");
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(ie);
                    }
                    EventLoop stalled = mock(EventLoop.class);
                    when(stalled.name()).thenReturn("stalled-final-check");
                    when(stalled.isAlive()).thenReturn(false);
                    TimingPauser expiredPauser = mock(TimingPauser.class);
                    try {
                        doThrow(new TimeoutException("final start gate expired"))
                                .when(expiredPauser).pause(anyLong(), eq(TimeUnit.MILLISECONDS));
                    } catch (TimeoutException impossible) {
                        throw new AssertionError(impossible);
                    }
                    super.waitToStart(stalled, expiredPauser);
                    return;
                }
                super.waitToStart(waitfor, timeoutPauser);
            }
        };
        group.addHandler(new net.openhft.chronicle.core.threads.EventHandler() {
            @Override
            public net.openhft.chronicle.core.threads.HandlerPriority priority() {
                return net.openhft.chronicle.core.threads.HandlerPriority.REPLICATION;
            }
            @Override
            public boolean action() {
                repRunning.countDown();
                return false;
            }
            @Override
            public void loopFinished() {
                loopFinishedCalled.set(true);
                throw new IllegalStateException("secondary stop callback failure");
            }
        });
        group.addHandler(new net.openhft.chronicle.core.threads.EventHandler() {
            @Override
            public net.openhft.chronicle.core.threads.HandlerPriority priority() {
                return net.openhft.chronicle.core.threads.HandlerPriority.CONCURRENT;
            }
            @Override
            public boolean action() {
                concRunning.countDown();
                return false;
            }
        });
        CoreEventLoop core = (CoreEventLoop) net.openhft.chronicle.core.Jvm.getField(EventGroup.class, "core").get(group);
        MonitorEventLoop monitor = (MonitorEventLoop) net.openhft.chronicle.core.Jvm.getField(EventGroup.class, "monitor").get(group);
        BlockingEventLoop blocking = (BlockingEventLoop) net.openhft.chronicle.core.Jvm.getField(EventGroup.class, "blocking").get(group);
        VanillaEventLoop rep = (VanillaEventLoop) net.openhft.chronicle.core.Jvm.getField(EventGroup.class, "replication").get(group);
        @SuppressWarnings("unchecked")
        java.util.List<VanillaEventLoop> concs = (java.util.List<VanillaEventLoop>) net.openhft.chronicle.core.Jvm.getField(EventGroup.class, "concThreads").get(group);
        VanillaEventLoop conc = concs.get(0);

        try {
            TimeoutException thrown = assertThrows(TimeoutException.class, group::start);
            assertNotNull(thrown.getCause());
            assertEquals("final start gate expired", thrown.getCause().getMessage());
            assertTrue(group.isStopped(), "EventGroup must be stopped before start() returns on failure");
            assertTrue(core.isStopped() && !core.isAlive(), "core loop leaked alive after failed start()");
            assertTrue(rep.isStopped() && !rep.isAlive(), "replication loop leaked alive after failed start()");
            assertTrue(conc.isStopped() && !conc.isAlive(), "concurrent loop leaked alive after failed start()");
            assertTrue(monitor.isStopped() && !monitor.isAlive(), "monitor loop leaked alive after failed start()");
            assertTrue(blocking.isStopped(), "blocking loop leaked after failed start()");
            assertTrue(loopFinishedCalled.get(), "started sibling handler must receive loopFinished()");
        } finally {
            group.close();
        }
    }
}
