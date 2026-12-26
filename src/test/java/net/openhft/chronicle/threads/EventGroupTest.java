/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.threads;

import net.openhft.chronicle.core.Jvm;
import net.openhft.chronicle.core.io.*;
import net.openhft.chronicle.core.threads.*;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.*;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static java.util.Collections.singleton;
import static net.openhft.chronicle.core.io.Closeable.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests the start and stop behaviour of an {@link EventGroup}.
 *
 * <p>The suite ensures that:
 * <ul>
 * <li>closing a paused blocking loop stops the group;</li>
 * <li>closing without starting marks the group as stopped;</li>
 * <li>{@code stop()} can be called more than once;</li>
 * <li>handlers remain active until the group is closed;</li>
 * <li>no extra threads remain after {@code stop()}.</li>
 * </ul>
 */
public class EventGroupTest extends ThreadsTestCommon {
    private static final RuntimeException RUNTIME_EXCEPTION = new RuntimeException("some random text");
    private final List<TestHandler> handlers = new ArrayList<>();

    @BeforeEach
    void handlersInit() {
        ignoreException("Monitoring a task which has finished ");
        setMonitorInitialDelayMs(1);
    }

    @Override
    public void preAfter() throws InterruptedException {
        setMonitorInitialDelayMs(10_000);

        for (TestHandler handler : this.handlers)
            handler.assertClosed();
        handlers.forEach(TestHandler::checkCloseOrder);
    }

    @Timeout(5)
    @Test
    void testEventLoopName() {
        try (final EventLoop eventGroup = EventGroup.builder()
                .withName("my-eg/")
                .build()) {
            assertEquals("my-eg", eventGroup.name());
        }
    }

    @SuppressWarnings("InstantiatingAThreadWithDefaultRunMethod")
    @Timeout(5)
    @Test
    void testSimpleEventGroupTest() throws InterruptedException {

        final AtomicInteger value = new AtomicInteger();

        Thread t;
        try (final EventLoop eventGroup = EventGroup.builder()
                .withPriorities(HandlerPriority.MEDIUM)
                .build()) {
            eventGroup.start();
            t = new Thread();
            t.start();
            eventGroup.addHandler(() -> {
                if (value.get() == 10)
                    // throw this if you don't wish to be called back
                    throw new InvalidEventHandlerException();
                value.incrementAndGet();
                return true;
            });

            final long start = System.currentTimeMillis();
            while (!Thread.currentThread().isInterrupted() && value.get() != 10) {
                Jvm.pause(10);
            }

            assertTrue(System.currentTimeMillis() < start + TimeUnit.SECONDS.toMillis(5));

            for (int i = 0; i < 10; i++) {
                assertEquals(10, value.get());
                Jvm.pause(1);
            }
        }
        t.join(100);
        try {
            assertFalse(t.isAlive());
        } finally {
            t.interrupt();
        }
    }

    @Timeout(5)
    @Test
    void testSimpleEventGroupPrivateGroup() throws Exception {
        doTestSimpleEventGroup(true);
    }

    @Timeout(5)
    @Test
    void testSimpleEventGroupNonPrivateGroup() throws Exception {
        doTestSimpleEventGroup(false);
    }

    @SuppressWarnings("try") // Closing from the event-loop thread is the behaviour under test.
    private void doTestSimpleEventGroup(boolean privateGroup) throws Exception {
        CompletableFuture<Void> attemptedClose = new CompletableFuture<>();
        try (final EventLoop eventGroup = EventGroup.builder()
                .withName("private:" + privateGroup)
                .withPriorities(HandlerPriority.MEDIUM)
                .withPrivateGroup(privateGroup)
                .withPauser(Pauser.millis(10))
                .build()) {
            eventGroup.start();
            eventGroup.addHandler(() -> {
                try {
                    if (privateGroup)
                        eventGroup.close();
                    else
                        assertThrows(ThreadingIllegalStateException.class, eventGroup::close);
                    attemptedClose.complete(null);
                } catch (Throwable failure) {
                    attemptedClose.completeExceptionally(failure);
                }
                throw InvalidEventHandlerException.reusable();
            });
            attemptedClose.get(2, TimeUnit.SECONDS);
            assertEquals(privateGroup, eventGroup.isClosed());
        }
    }

    @Test
    @Timeout(5)
    @SuppressWarnings("try") // The second close deliberately overlaps the first close.
    void concurrentCloseWhileHandlerFinishes() throws Exception {
        CountDownLatch finishing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService closer = Executors.newSingleThreadExecutor();
        try (EventGroup group = EventGroup.builder().withPriorities(HandlerPriority.MEDIUM).build()) {
            CountDownLatch started = new CountDownLatch(1);
            group.addHandler(new EventHandler() {
                @Override public boolean action() {
                    started.countDown();
                    return false;
                }

                @Override public void loopFinished() {
                    finishing.countDown();
                    boolean interrupted = false;
                    while (true) {
                        try {
                            release.await();
                            break;
                        } catch (InterruptedException expectedDuringShutdown) {
                            interrupted = true;
                        }
                    }
                    if (interrupted)
                        Thread.currentThread().interrupt();
                }
            });
            group.start();
            assertTrue(started.await(1, TimeUnit.SECONDS), "Handler did not start");
            Future<?> firstClose = closer.submit(group::close);
            try (AutoCloseable finishClose = () -> {
                release.countDown();
                firstClose.get(2, TimeUnit.SECONDS);
            }) {
                assertTrue(finishing.await(1, TimeUnit.SECONDS), "Close did not reach handler completion");
                assertTrue(group.isClosing());
                assertFalse(firstClose.isDone());
                group.close();
                assertFalse(firstClose.isDone(), "First close must still be held at handler completion");
            }
            assertTrue(group.isClosed());
            assertTrue(group.isStopped());
        } finally {
            release.countDown();
            closer.shutdownNow();
            assertTrue(closer.awaitTermination(1, TimeUnit.SECONDS), "Closer did not terminate");
        }
    }

    @Timeout(5)
    @Test
    void testClosePausedBlockingEventLoop() {
        final EventLoop eventGroup = EventGroup.builder().build();
        eventGroup.start();
        eventGroup.addHandler(new PausingBlockingEventHandler());
        eventGroup.close();
        assertTrue(eventGroup.isClosed());
        assertTrue(eventGroup.isStopped());
    }

    @Timeout(5)
    @Test
    void testCloseAwaitTermination() {
        final EventLoop eventGroup = EventGroup.builder().build();
        eventGroup.start();
        eventGroup.close();
        assertTrue(eventGroup.isClosed());
        assertTrue(eventGroup.isStopped());
    }

    @Timeout(5)
    @Test
    void testCloseStopAwaitTermination() {
        final EventLoop eventGroup = EventGroup.builder().build();
        eventGroup.start();
        eventGroup.stop();
        eventGroup.close();
        assertTrue(eventGroup.isClosed());
        assertTrue(eventGroup.isStopped());
    }

    @Timeout(5)
    @Test
    void testCloseStopIdempotent() {
        final EventLoop eventGroup = EventGroup.builder().build();
        eventGroup.start();
        eventGroup.stop();
        eventGroup.stop();
        eventGroup.close();
        assertTrue(eventGroup.isClosed());
        assertTrue(eventGroup.isStopped());
    }

    @Timeout(5)
    @Test
    void testCloseAwaitTerminationWithoutStarting() {
        final EventLoop eventGroup = EventGroup.builder().build();
        eventGroup.close();
        assertTrue(eventGroup.isClosed());
        assertTrue(eventGroup.isStopped());
    }

    @Timeout(5)
    @Test
    void checkNoThreadsCreatedIfEventGroupNotStarted() {
        final ThreadDump threadDump = new ThreadDump();
        try (final EventLoop eventGroup = EventGroup.builder().build()) {
            for (HandlerPriority hp : HandlerPriority.values())
                eventGroup.addHandler(new EventGroupTest.TestHandler(hp));
            threadDump.assertNoNewThreads();
        }
    }

    @Timeout(5)
    @Test
    void checkAllEventHandlerTypesStartAndStop() throws InterruptedException {
        try (final EventLoop eventGroup = EventGroup.builder().build()) {
            for (HandlerPriority hp : HandlerPriority.values())
                eventGroup.addHandler(new EventGroupTest.TestHandler(hp));
            eventGroup.start();
            for (TestHandler handler : this.handlers)
                handler.assertStarted();
        }
    }

    @Timeout(5)
    @Test
    void checkNoThreadsAfterStopCalled() throws InterruptedException {
        final ThreadDump threadDump = new ThreadDump();
        try (final EventLoop eventGroup = EventGroup.builder().build()) {
            for (HandlerPriority hp : HandlerPriority.values())
                eventGroup.addHandler(new EventGroupTest.TestHandler(hp));
            eventGroup.start();
            for (TestHandler handler : this.handlers)
                handler.assertStarted();
            eventGroup.stop();
            threadDump.assertNoNewThreads();
            handlers.forEach(testHandler -> assertNotEquals(0, testHandler.loopFinishedNS.get()));
        }
    }

    @Timeout(5)
    @Test
    void checkHandlersNotClosedAfterStop() throws InterruptedException {
        try (final EventLoop eventGroup = EventGroup.builder().build()) {
            for (HandlerPriority hp : HandlerPriority.values())
                eventGroup.addHandler(new EventGroupTest.TestHandler(hp));
            eventGroup.start();
            for (TestHandler handler : this.handlers)
                handler.assertStarted();
            eventGroup.stop();
            handlers.forEach(testHandler -> assertFalse(testHandler.isClosing()));
        }
        handlers.forEach(testHandler -> assertTrue(testHandler.isClosed()));
    }

    @Timeout(5)
    @Test
    void checkHandlersClosedImmediatelyOnInvalidHandlerException() throws InterruptedException {
        try (final EventLoop eventGroup = EventGroup.builder().build()) {
            for (HandlerPriority hp : HandlerPriority.values())
                eventGroup.addHandler(new EventGroupTest.TestHandler(hp, ExceptionType.INVALID_EVENT_HANDLER));
            eventGroup.start();
            for (TestHandler handler : this.handlers)
                handler.assertStarted();
            for (TestHandler handler : this.handlers)
                handler.assertClosed();
        }
    }

    @Timeout(5)
    @Test
    void checkAllEventHandlerTypesStartAndStopAddAgain() throws InterruptedException {
        expectException("Only one high handler supported was TestHandler");
        try (final EventLoop eventGroup = EventGroup.builder().build()) {
            for (HandlerPriority hp : HandlerPriority.values())
                eventGroup.addHandler(new EventGroupTest.TestHandler(hp));
            for (TestHandler handler : this.handlers) {
                handler.assertInstalled();
                assertEquals(1, handler.started.getCount());
            }
            eventGroup.start();
            for (TestHandler handler : this.handlers)
                handler.assertStarted();
            // add more after start
            for (HandlerPriority hp : HandlerPriority.values())
                eventGroup.addHandler(new EventGroupTest.TestHandler(hp));
            for (TestHandler handler : this.handlers)
                handler.assertStarted();
        }
    }

    @Timeout(5)
    @Test
    void checkExecutedInOrderOfPriorityInline() throws InterruptedException {
        checkExecutedOrderOfPriority(HandlerPriority.MEDIUM, HandlerPriority.HIGH, HandlerPriority.MEDIUM);
    }

    @Timeout(5)
    @Test
    void checkExecutedInOrderOfPriorityLoop() throws InterruptedException {
        checkExecutedOrderOfPriority(HandlerPriority.MEDIUM, HandlerPriority.MEDIUM, HandlerPriority.HIGH, HandlerPriority.MEDIUM, HandlerPriority.MEDIUM, HandlerPriority.MEDIUM);
    }

    private void checkExecutedOrderOfPriority(HandlerPriority... priorities) throws InterruptedException {
        try (final EventLoop eventGroup = EventGroup.builder().build()) {
            for (HandlerPriority priority : priorities)
                eventGroup.addHandler(new TestHandler(priority));
            eventGroup.start();
            for (TestHandler handler : this.handlers)
                handler.assertStarted();
            this.handlers.sort(Comparator.comparing(TestHandler::priority));
            long l0;
            long l1;
            do {
                Jvm.pause(1);
                l0 = this.handlers.get(0).firstActionNs.get();
                l1 = this.handlers.get(1).firstActionNs.get();
            } while (!Thread.currentThread().isInterrupted() && (l0 == 0 || l1 == 0));
            assertTrue(l0 < l1);
        }
        Jvm.pause(100);
        assertTrue(this.handlers.get(0).actionCalled.get() > this.handlers.get(1).actionCalled.get());
    }

    @Timeout(5)
    @Test
    void checkAllEventHandlerTypesStartInvalidEventHandlerException() throws InterruptedException {
        checkException(ExceptionType.INVALID_EVENT_HANDLER);
    }

    private void checkException(ExceptionType exceptionType) throws InterruptedException {
        try (final EventLoop eventGroup = EventGroup.builder().build()) {
            for (HandlerPriority hp : HandlerPriority.values())
                eventGroup.addHandler(new TestHandler(hp, exceptionType));
            eventGroup.start();
            for (TestHandler handler : this.handlers)
                handler.assertStarted();
            Jvm.pause(100);
        }
        for (TestHandler handler : this.handlers) {
            assertEquals(1, handler.actionCalled.get(), "expected called once only " + handler);
        }
    }

    // TODO: checkAllEventHandlerTypesContinueRuntimeException()

    @Timeout(5)
    @Test
    void testCloseAddHandler() {
        try (final EventLoop eventGroup = EventGroup.builder().build()) {
            closeQuietly(eventGroup); // Direct call to close causes an unsuppressable warning in Java 21+
            for (HandlerPriority hp : HandlerPriority.values()) {
                final TestHandler handler = new TestHandler(hp);
                try {
                    eventGroup.addHandler(handler);
                    fail("Should have failed " + handler);
                } catch (RejectedExecutionException e) {
                    // this is what we want
                }
            }
            handlers.clear();
        }
    }

    @Timeout(5)
    @Test
    void testEventGroupNoCoreEventLoop() {
        final AtomicReference<EventLoop> ref = new AtomicReference<>();
        try (EventLoop eg = EventGroup.builder()
                .withConcurrentThreadsNum(0)
                .withPriorities(HandlerPriority.REPLICATION)
                .build()) {
            ref.set(eg);
            eg.unpause();
        }
        assertTrue(ref.get().isClosed());
    }

    @Test
    void inEventLoop() {
        try (EventGroup eg = EventGroup.builder().build()) {
            eg.start();
            assertFalse(EventLoop.inEventLoop());
            Set<HandlerPriority> priorities = new ConcurrentSkipListSet<>();
            for (HandlerPriority priority : HandlerPriority.values()) {
                eg.addHandler(new EventHandler() {
                    @Override
                    public boolean action() throws InvalidEventHandlerException {
                        try {
                            assertTrue(EventLoop.inEventLoop(), priority.name());
                            priorities.add(priority);
                        } catch (Throwable t) {
                            //noinspection CallToPrintStackTrace
                            t.printStackTrace();
                        }
                        throw new InvalidEventHandlerException("done");
                    }

                    @Override
                    public @NotNull HandlerPriority priority() {
                        return priority;
                    }
                });
            }

            EnumSet<HandlerPriority> allPriorities = EnumSet.allOf(HandlerPriority.class);
            for (int i = 1; i < 30; i++) {
                Jvm.pause(i);
                if (priorities.equals(allPriorities))
                    break;
            }
            allPriorities.removeAll(priorities);
            if (!allPriorities.isEmpty())
                fail("Priorities failed " + allPriorities);
        }
    }

    @Test
    void handlersWithASharedResourceShutdownGracefully() {
        EventGroup eventGroup = EventGroup.builder().build();
        CloseableResource resource = new CloseableResource();
        for (HandlerPriority handlerPriority : HandlerPriority.values()) {
            IntStream.of(4).forEach(i -> eventGroup.addHandler(new SharedResourceUsingHandler(resource, handlerPriority)));
        }
        eventGroup.start();
        Jvm.pause(1000);
        eventGroup.close();
        assertTrue(resource.isClosed());
    }

    @Test
    void daemonParameterShouldBeUsedWhenCreatingReplicationEventLoop() throws IllegalAccessException {
        try (final EventGroup eventGroup = EventGroup.builder()
                .withDaemon(false)
                .withPriorities(HandlerPriority.REPLICATION)
                .build()) {
            eventGroup.addHandler(new TestHandler(HandlerPriority.REPLICATION));  // replication EventLoop is lazily created
            final MediumEventLoop replication = (MediumEventLoop) Jvm.getField(EventGroup.class, "replication").get(eventGroup);
            assertFalse(replication.daemon);
        }
    }

    @Test
    void lifecycleEventsAreCalledAtAppropriateTimesByAppropriateThreads() {
        lifecycleEventsAreCalledAtAppropriateTimesByAppropriateThreads_ForPriorities(Arrays.stream(HandlerPriority.values()).collect(Collectors.toSet()));
        // You get a MediumEventLoop instead of a VanillaEventLoop when you only have medium priority
        lifecycleEventsAreCalledAtAppropriateTimesByAppropriateThreads_ForPriorities(singleton(HandlerPriority.MEDIUM));
    }

    private void lifecycleEventsAreCalledAtAppropriateTimesByAppropriateThreads_ForPriorities(Set<HandlerPriority> priorities) {
        handlers.clear();
        EventGroup eventGroup = EventGroup.builder().withPriorities(priorities).build();
        for (HandlerPriority handlerPriority : priorities) {
            final TestHandler handler = new TestHandler(handlerPriority);
            eventGroup.addHandler(handler);
        }
        handlers.forEach(handler -> assertEquals(0, handler.loopStartedNS.get(), handler.priority + " was loopStarted before loop started, priorities=" + priorities));
        eventGroup.start();
        handlers.forEach(handler -> assertEquals(0, handler.loopFinishedNS.get(), handler.priority + " was loopFinished before loop finished, priorities=" + priorities));
        Jvm.pause(1000);
        handlers.forEach(handler -> assertNotEquals(0, handler.loopStartedNS.get(), handler.priority + " was not loopStarted when loop started, priorities=" + priorities));
        eventGroup.close();
        handlers.forEach(handler -> assertNotEquals(0, handler.loopFinishedNS.get(), handler.priority + " was not loopFinished when loop finished, priorities=" + priorities));
    }

    private static Stream<List<HandlerPriority>> egCloseParams() {
        return Stream.of(
                Collections.singletonList(HandlerPriority.MEDIUM),
                Arrays.asList(HandlerPriority.MEDIUM, HandlerPriority.HIGH),
                Arrays.asList(HandlerPriority.TIMER, HandlerPriority.HIGH),
                Arrays.asList(HandlerPriority.MEDIUM, HandlerPriority.BLOCKING, HandlerPriority.TIMER),
                Arrays.asList(HandlerPriority.MEDIUM, HandlerPriority.BLOCKING, HandlerPriority.TIMER, HandlerPriority.HIGH)
        );
    }

    /**
     * Run the event group and attempt to stop each of the inner event loops by handler priority
     */
    @ParameterizedTest()
    @MethodSource("egCloseParams")
    void closeEventGroupInWithinAndEventLoopThrowsException(List<HandlerPriority> priorities) {
        EventGroup eg = EventGroupBuilder.builder().build();
        try {
            Map<HandlerPriority, AtomicBoolean> eventHandlerFinishedForPriority = new HashMap<>();
            Map<HandlerPriority, AtomicBoolean> exceptionThrownInHandlerForPriority = new HashMap<>();

            for (final HandlerPriority priority : priorities) {

                if (exceptionThrownInHandlerForPriority.containsKey(priority)) {
                    continue; // dont test overlapping priorities
                }

                AtomicBoolean eventHandlerFinished = eventHandlerFinishedForPriority.computeIfAbsent(priority, p -> new AtomicBoolean());
                AtomicBoolean exceptionThrownInHandler = exceptionThrownInHandlerForPriority.computeIfAbsent(priority, p -> new AtomicBoolean());

                EventHandler closingEventHandler = new EventHandler() {
                    @Override
                    public boolean action() throws InvalidEventHandlerException, InvalidMarshallableException {
                        try {
                            eg.close();
                            return true;
                        } catch (ThreadingIllegalStateException e) {
                            exceptionThrownInHandler.set(true);
                            throw InvalidEventHandlerException.reusable();
                        }
                    }

                    @Override
                    public void loopFinished() {
                        eventHandlerFinished.set(true);
                    }

                    @Override
                    public @NotNull HandlerPriority priority() {
                        return priority;
                    }
                };

                eg.addHandler(closingEventHandler);
            }
            eg.start();

            long timeoutTime = System.currentTimeMillis() + 500;
            while (!exceptionThrownInHandlerForPriority.values().stream().allMatch(AtomicBoolean::get)) {
                if (System.currentTimeMillis() > timeoutTime) {
                    final List<HandlerPriority> handlerPrioritiesThatDidntFinish = eventHandlerFinishedForPriority.keySet().stream().filter(k -> !eventHandlerFinishedForPriority.get(k).get()).collect(Collectors.toList());
                    if (handlerPrioritiesThatDidntFinish.isEmpty()) {
                        Assertions.fail("Event group didn't throw an exception when attempting to close!");
                    } else {
                        Assertions.fail("Handlers for " + handlerPrioritiesThatDidntFinish + " didn't finish");
                    }
                }
                Jvm.pause(10);
            }

            assertTrue(eg.isAlive());
            assertFalse(eg.isStopped());
            assertFalse(eg.isClosed());
            assertFalse(eg.isClosing());
        } finally {
            eg.close();

            assertTrue(eg.isClosed());
        }
    }

    static class CloseableResource extends AbstractCloseable {

        CloseableResource() {
            singleThreadedCheckDisabled(true);
        }

        @Override
        protected void performClose() throws IllegalStateException {
            Jvm.startup().on(CloseableResource.class, "Being closed!");
        }

        void use() {
            throwExceptionIfClosed();
        }
    }

    static class SharedResourceUsingHandler extends AbstractCloseable implements EventHandler {

        private final CloseableResource closeableResource;
        private final HandlerPriority priority;

        SharedResourceUsingHandler(CloseableResource closeableResource, HandlerPriority priority) {
            this.closeableResource = closeableResource;
            this.priority = priority;
        }

        @Override
        public @NotNull HandlerPriority priority() {
            return priority;
        }

        @Override
        public boolean action() {
            Jvm.pause(ThreadLocalRandom.current().nextInt(10));
            if (closeableResource.isClosing()) {
                Jvm.error().on(SharedResourceUsingHandler.class, "Handler with priority " + priority + " interacting with closed resource");
            }
            closeableResource.use();
            return true;
        }

        @Override
        protected void performClose() {
            closeableResource.close();
        }
    }

    enum ExceptionType {
        NONE {
            @Override
            void throwIt() {
            }
        },
        INVALID_EVENT_HANDLER {
            @Override
            void throwIt() throws InvalidEventHandlerException {
                throw new InvalidEventHandlerException();
            }
        },
        RUNTIME {
            @Override
            void throwIt() {
                throw RUNTIME_EXCEPTION;
            }
        };

        abstract void throwIt() throws InvalidEventHandlerException;
    }

    private static class PausingBlockingEventHandler implements EventHandler {
        @Override
        public boolean action() {
            LockSupport.parkNanos(Long.MAX_VALUE);
            return false;
        }

        @NotNull
        @Override
        public HandlerPriority priority() {
            return HandlerPriority.BLOCKING;
        }
    }

    class TestHandler extends SimpleCloseable implements EventHandler, Closeable {
        final CountDownLatch installed = new CountDownLatch(1);
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch closed = new CountDownLatch(1);
        final AtomicLong loopFinishedNS = new AtomicLong();
        final AtomicLong loopStartedNS = new AtomicLong();
        final AtomicLong closedNS = new AtomicLong();
        final AtomicLong firstActionNs = new AtomicLong();
        final HandlerPriority priority;
        final ExceptionType exceptionType;
        final AtomicInteger actionCalled = new AtomicInteger();

        TestHandler(HandlerPriority priority) {
            this(priority, ExceptionType.NONE);
        }

        TestHandler(HandlerPriority priority, ExceptionType exceptionType) {
            this.priority = priority;
            this.exceptionType = exceptionType;
            handlers.add(this);
        }

        @Override
        public boolean action() throws InvalidEventHandlerException {
            // // System.out.println("action " + priority + " " + super.toString());
            assertEquals(0, installed.getCount(), "eventLoop must be called before the first " +
                    "action call (priority=" + priority + " )");

            actionCalled.incrementAndGet();
            exceptionType.throwIt();
            if (priority == HandlerPriority.BLOCKING)
                LockSupport.park();
            this.firstActionNs.compareAndSet(0, System.nanoTime());
            Jvm.pause(1);
            return false;
        }

        @Override
        public void loopStarted() {
            assertTrue(loopStartedNS.compareAndSet(0, System.nanoTime()), "loopStarted should only ever be called once " + this);
            started.countDown();
            assertTrue(EventLoop.inEventLoop(), "loopStarted should be called on EL thread (called on `"
                    + Thread.currentThread().getName()
                    + "`, priority=" + priority + " )");
        }

        @NotNull
        @Override
        public HandlerPriority priority() {
            return priority;
        }

        @Override
        public void eventLoop(EventLoop eventLoop) {
            installed.countDown();
        }

        @Override
        public void loopFinished() {
            assertTrue(loopFinishedNS.compareAndSet(0, System.nanoTime()), "loopFinished called once only " + this);
            assertTrue(EventLoop.inEventLoop(), "loopFinished should be called on EL thread (called on `"
                    + Thread.currentThread().getName()
                    + "`, priority=" + priority + " )");
            Jvm.busyWaitMicros(1);
        }

        @Override
        protected void performClose() {
            super.performClose();

            // // System.out.println("closed " + this);
            closed.countDown();
            assertTrue(closedNS.compareAndSet(0, System.nanoTime()), "close should be called once only " + this);
        }

        void assertStarted() throws InterruptedException {
            assertTrue(started.await(1000, TimeUnit.MILLISECONDS), String.format("Handler with priority %s was never started", priority));
        }

        void assertInstalled() throws InterruptedException {
            assertTrue(installed.await(100, TimeUnit.MILLISECONDS), String.format("Handler with priority %s was never installed", priority));
        }

        void assertClosed() throws InterruptedException {
            assertTrue(closed.await(100, TimeUnit.MILLISECONDS), String.format("Handler with priority %s was never closed", priority));
        }

        void checkCloseOrder() {
            // We call loopFinished if and only if we called loopStarted
            if (loopStartedNS.get() != 0) {
                assertNotEquals(0, loopFinishedNS.get(), this.toString());
                assertNotEquals(0, closedNS.get(), this.toString());
                assertTrue(loopFinishedNS.get() < closedNS.get(), this.toString());
            } else {
                assertEquals(0, loopFinishedNS.get());
            }
        }

        @Override
        public String toString() {
            return "TestHandler{" +
                    "priority=" + priority +
                    ", loopFinishedNS=" + loopFinishedNS +
                    ", closedNS=" + closedNS +
                    ", started=" + started.getCount() +
                    '}';
        }
    }
}
