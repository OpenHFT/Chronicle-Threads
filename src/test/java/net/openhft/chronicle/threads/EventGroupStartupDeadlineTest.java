/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.threads;

import net.openhft.chronicle.core.Jvm;
import net.openhft.chronicle.core.io.ClosedIllegalStateException;
import net.openhft.chronicle.core.threads.EventHandler;
import net.openhft.chronicle.core.threads.EventLoop;
import net.openhft.chronicle.core.threads.HandlerPriority;
import org.junit.jupiter.api.Test;

import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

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
            group.start();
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
            group.start();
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
            group.start();
            group.waitToStart(loop, pauser);
        }
        verify(loop).isAlive();
        verifyNoInteractions(pauser);
    }

    @Test
    void acceptsARealWorkerStartingDuringTheFinalPause() {
        try (EventGroup group = EventGroup.builder().withName("real-recheck").build();
             VanillaEventLoop core = new VanillaEventLoop(null, "deadline-core", Pauser.balanced(),
                     1, true, "none", VanillaEventLoop.ALLOWED_PRIORITIES)) {
            group.start();
            TimingPauser deadlinePauser = new YieldingPauser(2) {
                @Override
                public void pause(long timeout, TimeUnit timeUnit) throws TimeoutException {
                    core.start();
                    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                    while (!core.isAlive() && System.nanoTime() < end) {
                        Thread.yield();
                    }
                    throw new TimeoutException("deadline reached right as real worker started");
                }
            };
            group.waitToStart(core, deadlinePauser);
            assertTrue(core.isAlive());
        }
    }

    @Test
    void stopDuringTheFinalPauseCancelsTheWait() throws Exception {
        EventLoop loop = mock(EventLoop.class);
        TimingPauser pauser = mock(TimingPauser.class);
        try (EventGroup group = EventGroup.builder().build()) {
            group.start();
            doAnswer(invocation -> {
                group.stop();
                throw new TimeoutException("shutdown won");
            }).when(pauser).pause(anyLong(), eq(TimeUnit.MILLISECONDS));
            group.waitToStart(loop, pauser);
            assertTrue(group.isStopped());
        }
        assertEquals(0, countExceptions("Timed out waiting for start"));
    }

    @Test
    void groupShutdownToleratesAChildClosedDuringStartup() {
        try (EventGroup group = new StartupGroup() {
            @Override
            void waitToStart(EventLoop child, TimingPauser pauser) {
                close();
                child.start();
            }
        }) {
            assertDoesNotThrow(group::start);
            assertTrue(group.isClosed());
        }
    }

    @Test
    void groupShutdownToleratesARejectedMonitorDuringStartup() {
        try (EventGroup group = new StartupGroup() {
            private int checks = -1;

            @Override
            void waitToStart(EventLoop child, TimingPauser pauser) {
                super.waitToStart(child, pauser);
                if (child != this)
                    checks = 0;
            }

            @Override
            protected boolean isStarted() {
                boolean started = super.isStarted();
                // Stop wins after the last check, just before the group registers its core-loop monitor.
                if (checks >= 0 && ++checks == 2) {
                    checks = -1;
                    stop();
                }
                return started;
            }
        }) {
            assertDoesNotThrow(group::start);
            assertTrue(group.isStopped());
        }
    }

    @Test
    void unexpectedChildClosureStopsTheGroupAndPropagates() {
        try (EventGroup group = new StartupGroup() {
            @Override
            void waitToStart(EventLoop child, TimingPauser pauser) {
                child.close();
                child.start();
            }
        }) {
            assertThrows(ClosedIllegalStateException.class, group::start);
            assertTrue(group.isStopped());
        }
    }

    @Test
    void startupErrorRemainsPrimaryWhenStopAlsoFails() {
        AssertionError startup = new AssertionError("startup failed");
        AssertionError cleanup = new AssertionError("stop failed");
        assertStartupFailure(startup, cleanup);
        assertArrayEquals(new Throwable[]{cleanup}, startup.getSuppressed());
    }

    @Test
    void sameFailureFromStartupAndStopIsNotSuppressedOnItself() {
        AssertionError failure = new AssertionError("shared failure");
        assertStartupFailure(failure, failure);
        assertEquals(0, failure.getSuppressed().length);
    }

    private static void assertStartupFailure(AssertionError startup, AssertionError cleanup) {
        try (EventGroup group = new StartupGroup() {
            @Override
            void waitToStart(EventLoop child, TimingPauser pauser) {
                throw startup;
            }

            @Override
            protected void performStopFromStarted() {
                super.performStopFromStarted();
                throw cleanup;
            }
        }) {
            assertSame(startup, assertThrows(AssertionError.class, group::start));
            assertTrue(group.isStopped());
        }
    }

    @Test
    void failedStartStopsAlreadyStartedSiblingLoopsAndPreservesStartupTimeout() throws Exception {
        expectException("Timed out waiting for start");
        expectException("secondary stop callback failure");
        AtomicBoolean loopFinishedCalled = new AtomicBoolean();
        CountDownLatch repRunning = new CountDownLatch(1);
        CountDownLatch concRunning = new CountDownLatch(1);
        EventLoop stalled = mock(EventLoop.class);
        when(stalled.name()).thenReturn("stalled-final-check");
        TimingPauser expiredPauser = mock(TimingPauser.class);
        TimeoutException expired = new TimeoutException("final start gate expired");
        doThrow(expired).when(expiredPauser).pause(anyLong(), eq(TimeUnit.MILLISECONDS));

        try (EventGroup group = new StartupGroup() {
            @Override
            void waitToStart(EventLoop waitfor, TimingPauser timeoutPauser) {
                if (waitfor != this) {
                    super.waitToStart(waitfor, timeoutPauser);
                    return;
                }
                try {
                    assertTrue(repRunning.await(2, TimeUnit.SECONDS), "replication sibling must be running");
                    assertTrue(concRunning.await(2, TimeUnit.SECONDS), "concurrent sibling must be running");
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(ie);
                }
                super.waitToStart(stalled, expiredPauser);
            }
        }) {
            group.addHandler(new EventHandler() {
                @Override
                public HandlerPriority priority() {
                    return HandlerPriority.REPLICATION;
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
            group.addHandler(new EventHandler() {
                @Override
                public HandlerPriority priority() {
                    return HandlerPriority.CONCURRENT;
                }

                @Override
                public boolean action() {
                    concRunning.countDown();
                    return false;
                }
            });

            CoreEventLoop core = Jvm.getValue(group, "core");
            MonitorEventLoop monitor = Jvm.getValue(group, "monitor");
            BlockingEventLoop blocking = Jvm.getValue(group, "blocking");
            VanillaEventLoop rep = Jvm.getValue(group, "replication");
            List<VanillaEventLoop> concs = Jvm.getValue(group, "concThreads");
            VanillaEventLoop conc = concs.get(0);

            TimeoutException thrown = assertThrows(TimeoutException.class, group::start);
            assertSame(expired, thrown.getCause());
            assertTrue(group.isStopped(), "EventGroup must be stopped before start() returns on failure");
            assertTrue(core.isStopped() && !core.isAlive(), "core loop leaked alive after failed start()");
            assertTrue(rep.isStopped() && !rep.isAlive(), "replication loop leaked alive after failed start()");
            assertTrue(conc.isStopped() && !conc.isAlive(), "concurrent loop leaked alive after failed start()");
            assertTrue(monitor.isStopped() && !monitor.isAlive(), "monitor loop leaked alive after failed start()");
            assertTrue(blocking.isStopped(), "blocking loop leaked after failed start()");
            assertTrue(loopFinishedCalled.get(), "started sibling handler must receive loopFinished()");
        }
    }

    private static class StartupGroup extends EventGroup {
        @SuppressWarnings("deprecation")
        StartupGroup() {
            super(true, Pauser.balanced(), Pauser.balanced(), "none", "none", "startup-test", 1,
                    "none", Pauser::balanced, EnumSet.allOf(HandlerPriority.class),
                    Pauser::balanced);
        }
    }
}
