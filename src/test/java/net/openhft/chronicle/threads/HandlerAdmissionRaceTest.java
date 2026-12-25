/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.threads;

import net.openhft.chronicle.core.Jvm;
import net.openhft.chronicle.core.threads.EventHandler;
import net.openhft.chronicle.core.threads.EventLoop;
import net.openhft.chronicle.core.threads.HandlerPriority;
import net.openhft.chronicle.testframework.Waiters;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static net.openhft.chronicle.core.threads.HandlerPriority.*;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(15)
class HandlerAdmissionRaceTest extends ThreadsTestCommon {
    private final ExecutorService callers = Executors.newFixedThreadPool(4);

    @AfterEach
    void terminateCallers() throws InterruptedException {
        callers.shutdownNow();
        assertTrue(callers.awaitTermination(5, TimeUnit.SECONDS));
    }

    @Test
    void externalAddCompletesWhileStartupReentersGroup() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        CountDownLatch installed = new CountDownLatch(2);
        AtomicBoolean reenter = new AtomicBoolean();
        try (EventGroup group = EventGroup.builder().withPriorities(MEDIUM).build()) {
            group.addHandler(new Tracked(MEDIUM) {
                @Override
                public void loopStarted() {
                    entered.countDown();
                    await(resume);
                    if (reenter.get())
                        group.addHandler(startSignal(installed));
                }
            });
            try {
                group.start();
                await(entered);
                callers.submit(() -> group.addHandler(startSignal(installed))).get(2, TimeUnit.SECONDS);
                reenter.set(true);
            } finally {
                resume.countDown();
            }
            await(installed);
        }
    }

    @Test
    void stopInterruptsBlockedStartupAndClosesPendingHandlerOnce() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Tracked pending = new Tracked(MEDIUM);
        try (MediumEventLoop loop = medium()) {
            loop.addHandler(new Tracked(MEDIUM) {
                @Override
                public void loopStarted() {
                    entered.countDown();
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException expected) {
                        interrupted.countDown();
                    }
                }
            });
            loop.start();
            try {
                await(entered);
                callers.submit(() -> loop.addHandler(pending)).get(2, TimeUnit.SECONDS);
                callers.submit(loop::stop).get(2, TimeUnit.SECONDS);
                assertEquals(0, interrupted.getCount());
            } finally {
                release.countDown();
            }
        }
        assertEquals(0, pending.started.get());
        assertEquals(1, pending.finished.get(), "pending TCP hand-offs release their buffers here");
        assertEquals(1, pending.closed.get());
    }

    @Test
    void finishCanReenterStopAndWaitForRejectedAdd() throws Exception {
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch finishing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Tracked late = new Tracked(MEDIUM);
        try (MediumEventLoop loop = medium()) {
            loop.addHandler(new Tracked(MEDIUM) {
                @Override public void loopStarted() { running.countDown(); }
                @Override public void loopFinished() {
                    loop.stop();
                    finishing.countDown();
                    await(release);
                }
            });
            loop.start();
            await(running);
            Future<?> stop = callers.submit(loop::stop);
            try {
                await(finishing);
                callers.submit(() -> assertThrows(RejectedExecutionException.class, () -> loop.addHandler(late)))
                        .get(2, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
            stop.get(3, TimeUnit.SECONDS);
        }
        assertEquals(0, late.closed.get());
    }

    @Test
    void bindingCanStartItsOwnGroup() throws Exception {
        CountDownLatch running = new CountDownLatch(1);
        try (EventGroup group = EventGroup.builder().withPriorities(MEDIUM).build()) {
            Tracked handler = new Tracked(MEDIUM) {
                @Override public void eventLoop(EventLoop loop) { loop.start(); }
                @Override public void loopStarted() { running.countDown(); }
            };
            callers.submit(() -> group.addHandler(handler)).get(2, TimeUnit.SECONDS);
            await(running);
        }
    }

    @Test
    void sameBatchKeepsFifoOrderAndSurvivesAnInstallationFailure() {
        expectException("deliberate priority failure");
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(1);
        AtomicInteger visits = new AtomicInteger();
        AtomicInteger order = new AtomicInteger();
        Tracked failed = new Tracked(MEDIUM) {
            @Override public HandlerPriority priority() {
                if (visits.incrementAndGet() > 1)
                    throw new IllegalStateException("deliberate priority failure");
                return MEDIUM;
            }
        };
        try (MediumEventLoop loop = medium()) {
            loop.addHandler(new Tracked(MEDIUM) {
                @Override public void loopStarted() {
                    entered.countDown();
                    await(release);
                }
            });
            loop.start();
            try {
                await(entered);
                loop.addHandler(new Tracked(MEDIUM) {
                    @Override public void loopStarted() { order.compareAndSet(0, 1); }
                });
                loop.addHandler(failed);
                loop.addHandler(new Tracked(MEDIUM) {
                    @Override public void loopStarted() {
                        order.compareAndSet(1, 2);
                        done.countDown();
                    }
                });
            } finally {
                release.countDown();
            }
            await(done);
            assertEquals(2, order.get());
        }
        failed.assertNeverStartedAndClosed();
    }

    @Test
    void preStartInstallerCanOutliveCloseWithoutLosingHandlers() throws Exception {
        closeDuringInstallation(false);
    }

    @Test
    void startThenCloseDuringInstallationCompletesPendingHandOff() throws Exception {
        closeDuringInstallation(true);
    }

    private void closeDuringInstallation(boolean start) throws Exception {
        CountDownLatch binding = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Tracked first = new Tracked(MEDIUM) {
            @Override public void eventLoop(EventLoop loop) {
                binding.countDown();
                await(release);
            }
        };
        Tracked next = new Tracked(MEDIUM);
        try (MediumEventLoop loop = medium()) {
            Future<?> adding = callers.submit(() -> loop.addHandler(first));
            try {
                await(binding);
                if (start)
                    callers.submit(loop::start).get(2, TimeUnit.SECONDS);
                callers.submit(() -> loop.addHandler(next)).get(2, TimeUnit.SECONDS);
                callers.submit(loop::close).get(2, TimeUnit.SECONDS);
                assertEquals(0, first.closed.get(), "must not close during eventLoop()");
            } finally {
                release.countDown();
            }
            adding.get(2, TimeUnit.SECONDS);
        }
        first.assertNeverStartedAndClosed();
        assertEquals(0, next.started.get());
        assertEquals(start ? 1 : 0, next.finished.get());
        assertEquals(1, next.closed.get());
    }

    @Test
    void blockedFactoryDoesNotBlockCoreSecondAddOrShutdown() throws Exception {
        CountDownLatch creating = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch installed = new CountDownLatch(1);
        AtomicInteger creations = new AtomicInteger();
        Tracked first = new Tracked(CONCURRENT);
        Tracked second = new Tracked(CONCURRENT);
        try (EventGroup group = EventGroup.builder().withPriorities(MEDIUM, CONCURRENT)
                .withConcurrentThreadsNum(1).withConcurrentPauserSupplier(() -> {
                    creations.incrementAndGet();
                    creating.countDown();
                    await(release);
                    return Pauser.balanced();
                }).build()) {
            group.start();
            Future<?> adding = callers.submit(() -> group.addHandler(first));
            try {
                await(creating);
                callers.submit(() -> group.addHandler(second)).get(2, TimeUnit.SECONDS);
                callers.submit(() -> group.addHandler(startSignal(installed))).get(2, TimeUnit.SECONDS);
                await(installed);
                callers.submit(group::close).get(3, TimeUnit.SECONDS);
                assertEquals(1, creations.get());
                first.assertNeverStartedAndClosed();
                second.assertNeverStartedAndClosed();
            } finally {
                release.countDown();
            }
            adding.get(2, TimeUnit.SECONDS);
        }
        first.assertNeverStartedAndClosed();
        second.assertNeverStartedAndClosed();
    }

    @Test
    void stopAfterChildPublicationRetainsTheFirstHandler() throws Exception {
        CountDownLatch installing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger visits = new AtomicInteger();
        Tracked first = new Tracked(CONCURRENT) {
            @Override public HandlerPriority priority() {
                if (visits.incrementAndGet() == 2) {
                    installing.countDown();
                    await(release);
                }
                return CONCURRENT;
            }
        };
        try (EventGroup group = EventGroup.builder().withPriorities(MEDIUM, CONCURRENT)
                .withConcurrentThreadsNum(1).build()) {
            group.start();
            Future<?> adding = callers.submit(() -> group.addHandler(first));
            try {
                await(installing);
                adding.get(2, TimeUnit.SECONDS);
                Future<?> stopping = callers.submit(group::stop);
                Waiters.waitForCondition("Group stopping", group::isStopped, 2000);
                release.countDown();
                stopping.get(3, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
        }
        assertEquals(1, first.finished.get());
        assertEquals(1, first.closed.get());
    }

    @Test
    void reentrantFactoryCanAddThenStopItsOwnGroup() throws Exception {
        AtomicReference<EventGroup> ref = new AtomicReference<>();
        Tracked first = new Tracked(CONCURRENT);
        Tracked second = new Tracked(CONCURRENT);
        try (EventGroup group = EventGroup.builder().withPriorities(MEDIUM, CONCURRENT)
                .withConcurrentThreadsNum(1).withConcurrentPauserSupplier(() -> {
                    ref.get().addHandler(second);
                    ref.get().stop();
                    return Pauser.balanced();
                }).build()) {
            ref.set(group);
            callers.submit(() -> group.addHandler(first)).get(2, TimeUnit.SECONDS);
            assertTrue(group.isStopped());
        }
        first.assertNeverStartedAndClosed();
        second.assertNeverStartedAndClosed();
    }

    @Test
    void failedCreationRetiresEveryAcceptedHandlerAndSealsTheSlot() {
        expectException("factory failed");
        AtomicReference<EventGroup> ref = new AtomicReference<>();
        Tracked first = new Tracked(CONCURRENT);
        Tracked second = new Tracked(CONCURRENT);
        Tracked late = new Tracked(CONCURRENT);
        try (EventGroup group = EventGroup.builder().withPriorities(MEDIUM, CONCURRENT)
                .withConcurrentThreadsNum(1).withConcurrentPauserSupplier(() -> {
                    ref.get().addHandler(second);
                    throw new IllegalStateException("factory failed");
                }).build()) {
            ref.set(group);
            group.addHandler(first);
            assertThrows(RejectedExecutionException.class, () -> group.addHandler(late));
        }
        first.assertNeverStartedAndClosed();
        second.assertNeverStartedAndClosed();
        assertEquals(0, late.closed.get());
    }

    @Test
    void allRoutesRejectStoppedAddsWithoutCallbackOrClose() {
        Tracked late = new Tracked(MEDIUM) {
            @Override public HandlerPriority priority() {
                throw new AssertionError("a stopped loop should reject before calling user code");
            }
        };
        try (MediumEventLoop core = medium();
             VanillaEventLoop vanilla = new VanillaEventLoop(null, "stopped", Pauser.balanced(), 1,
                     true, null, VanillaEventLoop.ALLOWED_PRIORITIES);
             BlockingEventLoop blocking = new BlockingEventLoop("blocked");
             MonitorEventLoop monitor = new MonitorEventLoop(null, Pauser.balanced());
             EventGroup group = EventGroup.builder().build()) {
            core.stop();
            vanilla.stop();
            blocking.stop();
            monitor.stop();
            group.stop();
            assertThrows(RejectedExecutionException.class, () -> core.addHandler(late));
            assertThrows(RejectedExecutionException.class, () -> vanilla.addHandler(late));
            assertThrows(RejectedExecutionException.class, () -> blocking.addHandler(late));
            assertThrows(RejectedExecutionException.class, () -> monitor.addHandler(late));
            for (HandlerPriority priority : HandlerPriority.values()) {
                Tracked handler = new Tracked(priority);
                assertThrows(RejectedExecutionException.class, () -> group.addHandler(handler));
                assertEquals(0, handler.bound.get());
                assertEquals(0, handler.closed.get());
            }
        }
        assertEquals(0, late.bound.get());
        assertEquals(0, late.closed.get());
    }

    @Test
    void stoppingRunningLoopRejectsWithoutTakingOwnership() throws Exception {
        CountDownLatch executing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Tracked rejected = new Tracked(MEDIUM);
        try (MediumEventLoop loop = medium()) {
            loop.addHandler(blockingHandler(executing, release));
            loop.start();
            await(executing);
            Future<?> stopping = callers.submit(loop::stop);
            try {
                Waiters.waitForCondition("STOPPING", loop::isStopped, 5000);
                assertThrows(RejectedExecutionException.class, () -> loop.addHandler(rejected));
                assertEquals(0, rejected.closed.get());
                assertEquals(0, rejected.started.get());
            } finally {
                release.countDown();
                stopping.get(5, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void stoppingGroupRejectsLazyReplicationWithoutCreatingChild() throws Exception {
        CountDownLatch executing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Tracked rejected = new Tracked(REPLICATION);
        try (EventGroup group = EventGroup.builder().withName("reject-child")
                .withPriorities(MEDIUM, REPLICATION).build()) {
            group.addHandler(blockingHandler(executing, release));
            group.start();
            await(executing);
            Future<?> stopping = callers.submit(group::stop);
            try {
                Waiters.waitForCondition("STOPPING", group::isStopped, 5000);
                assertThrows(RejectedExecutionException.class, () -> group.addHandler(rejected));
                assertNull(Jvm.getValue(group, "replication"));
                assertEquals(0, rejected.closed.get());
            } finally {
                release.countDown();
                stopping.get(5, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void creationAdmittedBeforeStopIsIncludedInStopSet() throws Exception {
        CountDownLatch coreEntered = new CountDownLatch(1);
        CountDownLatch releaseCore = new CountDownLatch(1);
        CountDownLatch creationEntered = new CountDownLatch(1);
        CountDownLatch finishCreation = new CountDownLatch(1);
        Tracked accepted = new Tracked(CONCURRENT);
        try (EventGroup group = EventGroup.builder().withName("admitted-child")
                .withPriorities(MEDIUM, CONCURRENT)
                .withConcurrentThreadsNum(1).withConcurrentPauserSupplier(() -> {
                    creationEntered.countDown();
                    await(finishCreation);
                    return Pauser.balanced();
                }).build()) {
            group.addHandler(blockingHandler(coreEntered, releaseCore));
            group.start();
            await(coreEntered);
            Future<?> adding = callers.submit(() -> group.addHandler(accepted));
            await(creationEntered);
            Future<?> stopping = callers.submit(group::stop);
            try {
                Waiters.waitForCondition("STOPPING", group::isStopped, 5000);
                finishCreation.countDown();
                adding.get(5, TimeUnit.SECONDS);
                releaseCore.countDown();
                stopping.get(5, TimeUnit.SECONDS);
                List<VanillaEventLoop> children = Jvm.getValue(group, "concThreads");
                assertNotNull(children.get(0), "This control must create the child");
                assertTrue(children.get(0).isStopped(), "Stop must include the admitted child");
                assertFalse(children.get(0).isAlive(), "No child may escape the completed stop");
            } finally {
                finishCreation.countDown();
                releaseCore.countDown();
            }
        }
        assertEquals(1, accepted.closed.get());
    }

    @Test
    void acceptedHandlerRetainsNormalLifecycle() {
        Tracked accepted = new Tracked(MEDIUM);
        try (MediumEventLoop loop = medium()) {
            loop.addHandler(accepted);
            loop.start();
            Waiters.waitForCondition("Handler started", () -> accepted.started.get() == 1, 5000);
            loop.stop();
            assertEquals(1, accepted.finished.get());
            assertEquals(0, accepted.closed.get());
        }
        assertEquals(1, accepted.closed.get());
    }

    private static EventHandler blockingHandler(CountDownLatch entered, CountDownLatch release) {
        return () -> {
            entered.countDown();
            await(release);
            return false;
        };
    }

    private static MediumEventLoop medium() {
        return new MediumEventLoop(null, "admission", Pauser.balanced(), true, null);
    }

    private static EventHandler startSignal(CountDownLatch latch) {
        return new Tracked(MEDIUM) {
            @Override public void loopStarted() { latch.countDown(); }
        };
    }

    private static void await(CountDownLatch latch) {
        boolean interrupted = false;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        try {
            while (latch.getCount() != 0) {
                try {
                    assertTrue(latch.await(deadline - System.nanoTime(), TimeUnit.NANOSECONDS));
                } catch (InterruptedException ignored) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted)
                Thread.currentThread().interrupt();
        }
    }

    // Deliberately non-idempotent so a second close is visible.
    private static class Tracked implements EventHandler, AutoCloseable {
        final AtomicInteger bound = new AtomicInteger();
        final AtomicInteger started = new AtomicInteger();
        final AtomicInteger finished = new AtomicInteger();
        final AtomicInteger closed = new AtomicInteger();
        final HandlerPriority priority;

        Tracked(HandlerPriority priority) {
            this.priority = priority;
        }

        @Override public HandlerPriority priority() { return priority; }
        @Override public boolean action() { return false; }
        @Override public void eventLoop(EventLoop loop) { bound.incrementAndGet(); }
        @Override public void loopStarted() { started.incrementAndGet(); }
        @Override public void loopFinished() { finished.incrementAndGet(); }
        @Override public void close() { closed.incrementAndGet(); }

        void assertNeverStartedAndClosed() {
            assertEquals(0, started.get());
            assertEquals(0, finished.get());
            assertEquals(1, closed.get());
        }
    }
}
