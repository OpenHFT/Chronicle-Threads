/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.threads;

import net.openhft.affinity.AffinityLock;
import net.openhft.chronicle.core.Jvm;
import net.openhft.chronicle.core.io.AbstractCloseable;
import net.openhft.chronicle.core.io.Closeable;
import net.openhft.chronicle.core.io.ClosedIllegalStateException;
import net.openhft.chronicle.core.threads.EventHandler;
import net.openhft.chronicle.core.threads.EventLoop;
import net.openhft.chronicle.core.threads.HandlerPriority;
import net.openhft.chronicle.core.threads.InvalidEventHandlerException;
import net.openhft.chronicle.threads.internal.EventLoopUtil;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static net.openhft.chronicle.threads.Threads.*;

/**
 * Event loop for HIGH and MEDIUM priority handlers.
 * <p>
 * The main loop runs on one thread and repeatedly executes HIGH then MEDIUM
 * handlers before pausing via the supplied {@link Pauser}.
 */
public class MediumEventLoop extends AbstractLifecycleEventLoop implements CoreEventLoop, Runnable, Closeable {
    public static final Set<HandlerPriority> ALLOWED_PRIORITIES =
            Collections.unmodifiableSet(
                    EnumSet.of(HandlerPriority.HIGH,
                            HandlerPriority.MEDIUM));
    public static final int NO_CPU = -1;

    protected static final EventHandler[] NO_EVENT_HANDLERS = {};
    // Runtime state excluded from Chronicle Wire marshalling.
    @SuppressWarnings("java:S2065")
    private final transient HandlerInbox inbox;
    @SuppressWarnings("java:S2065")
    private transient boolean submitted;
    @SuppressWarnings("java:S2065")
    private transient boolean starting;
    private transient boolean stoppedAfterStart;
    private transient boolean pendingFinished;

    @Nullable
    protected final transient EventLoop parent;
    @NotNull
    protected final transient ExecutorService service;
    protected final List<EventHandler> mediumHandlers = new CopyOnWriteArrayList<>();
    // Retain the protected queue for subclasses and for unstarted handlers
    // that have already been detached when shutdown seals the inbox.
    protected final ConcurrentLinkedQueue<EventHandler> newHandlers = new ConcurrentLinkedQueue<>();
    protected final Pauser pauser;
    protected final boolean daemon;
    private final String binding;

    @NotNull
    protected EventHandler[] mediumHandlersArray = NO_EVENT_HANDLERS;
    protected EventHandler highHandler = EventHandlers.NOOP;

    protected volatile long loopStartNS;
    @Nullable
    protected volatile Thread thread = null;

    /**
     * Construct an event loop.
     *
     * @param parent  parent loop or {@code null} when standalone
     * @param name    thread name for the worker
     * @param pauser  waiting policy used when no handler is active
     * @param daemon  true for a daemon thread
     * @param binding CPU affinity description such as "any" or "last-1"
     */
    @SuppressWarnings("this-escape")
    public MediumEventLoop(@Nullable final EventLoop parent,
                           final String name,
                           final Pauser pauser,
                           final boolean daemon,
                           final String binding) {
        this(parent, name, pauser, daemon, binding, new HandlerInbox());
    }

    MediumEventLoop(@Nullable EventLoop parent, String name, Pauser pauser, boolean daemon,
                    String binding, HandlerInbox inbox) {
        super(name);
        this.inbox = inbox;
        this.parent = parent;
        this.pauser = pauser;
        this.daemon = daemon;
        this.binding = binding;
        loopStartNS = NOT_IN_A_LOOP;
        service = Executors.newSingleThreadExecutor(new NamedThreadFactory(name, daemon, null, true));

        singleThreadedCheckDisabled(true);
    }

    public static void closeAll(@NotNull final List<EventHandler> handlers) {
        // do not remove the handler here, remove all at end instead
        Closeable.closeQuietly(handlers);
    }

    private static void clearUsedByThread(@NotNull EventHandler handler) {
        if (handler instanceof AbstractCloseable)
            ((AbstractCloseable) handler).singleThreadedCheckReset();
    }

    static String hasBeen(String offendingProperty) {
        return "MediumEventLoop has been " + offendingProperty;
    }

    protected static void removeHandler(final EventHandler handler, @NotNull final List<EventHandler> handlers) {
        // Close the handler before removing it from the list
        loopFinishedQuietly(handler);
        Closeable.closeQuietly(handler);
        try {
            if (DEBUG_REMOVING_HANDLERS)
                Jvm.debug().on(MediumEventLoop.class, "Removing " + handler.priority() + " " + handler);
            handlers.remove(handler);
        } catch (ArrayIndexOutOfBoundsException e2) {
            if (!handlers.isEmpty())
                throw e2;
        }
    }

    @Override
    @Nullable
    public Thread thread() {
        return thread;
    }

    @NotNull
    @Override
    public String toString() {
        return "MediumEventLoop{" +
                "name='" + name + '\'' +
                ", parent=" + parent +
                ", service=" + service +
                ", highHandler=" + highHandler +
                ", mediumHandlers=" + mediumHandlers +
                ", newHandlers=" + newHandlers +
                ", pauser=" + pauser +
                '}';
    }

    @Override
    protected void performStart() {
        inbox.signal(this::prepareOrStart);
    }

    // A pre-start installer hands the lists to the worker only after its last
    // callback returns. A concurrent start records work and never waits for it.
    private void prepareOrStart() {
        if (submitted || isStopped())
            return;
        if (!isStarted()) {
            inbox.drain(this::addNewHandler);
            return;
        }
        submitted = true;
        try {
            service.submit(this);
        } catch (RejectedExecutionException e) {
            if (!isStopped())
                throw e;
        }
    }

    boolean installingOnCurrentThread() {
        return inbox.isDrainer();
    }

    @Override
    public void unpause() {
        pauser.unpause();
    }

    @Override
    protected void performStopFromNew() {
        stopEventLoopThread();
    }

    @Override
    protected void performStopFromStarted() {
        stoppedAfterStart = true;
        stopEventLoopThread();
    }

    private void stopEventLoopThread() {
        inbox.seal();
        try {
            unpause();
        } finally {
            shutdownService();
        }
    }

    @Override
    public void addHandler(@NotNull final EventHandler handler) {
        rejectIfStopped();

        final HandlerPriority priority = handler.priority().alias();
        if (DEBUG_ADDING_HANDLERS)
            Jvm.debug().on(getClass(), "Adding " + priority + " " + handler + " to " + this.name);
        if (!ALLOWED_PRIORITIES.contains(priority)) {
            if (handler.priority() == HandlerPriority.MONITOR) {
                Jvm.warn().on(getClass(), "Ignoring " + handler.getClass());
            }
            throw new IllegalStateException(name() + ": Unexpected priority " + priority + " for " + handler);
        }
        addHandlerInternal(handler);
    }

    /**
     * Add a handler in the appropriate way given the thread adding the handler and the state of the loop
     */
    protected void addHandlerInternal(@NotNull EventHandler handler) {
        rejectIfStopped();
        if (thread == Thread.currentThread() && !starting) {
            if (inbox.isSealed())
                throw new RejectedExecutionException(name() + ": handler admission is closed");
            addNewHandler(handler);
        } else {
            inbox.offer(this, handler);
            handlerOffered();
        }
    }

    final void handlerOffered() {
        if (!isStarted()) {
            inbox.signal(this::prepareOrStart);
        } else {
            try {
                pauser.unpause();
            } catch (RuntimeException failure) {
                // Ownership has already transferred to the loop.
                Jvm.warn().on(getClass(), "Could not wake event loop", failure);
            }
        }
    }

    @Override
    public long loopStartNS() {
        return loopStartNS;
    }

    @Override
    @SuppressWarnings("try")
    public void run() {
        if (!inbox.enter())
            return;
        try {
            try (AffinityLock lock = AffinityLock.acquireLock(binding)) {
                if (!isStarted())
                    return;
                thread = Thread.currentThread();
                starting = true;
                loopStartedAllHandlers();
                starting = false;
                acceptNewHandlers();
                runLoop();
            } catch (ClosedIllegalStateException e) {
                if (!isClosing())
                    throw e;
            } finally {
                inbox.drainSealed(newHandlers::offer);
                if (thread != null)
                    loopFinishedAllHandlers();
                finishPending();
            }
        } catch (Throwable e) {
            Jvm.warn().on(getClass(), hasBeen("terminated due to exception"), e);
            stop();
        } finally {
            loopStartNS = NOT_IN_A_LOOP;
            thread = null;
            inbox.exit();
        }
    }

    protected void loopStartedAllHandlers() {
        if (loopStartedCall(this, highHandler)) {
            removeHighHandler();
        }

        loopStartedForHandlerList(mediumHandlers);
        updateMediumHandlersArray();
    }

    protected void loopStartedForHandlerList(@NotNull List<EventHandler> eventHandlerList) {
        List<EventHandler> removeHandlers = new ArrayList<>();
        for (EventHandler handler : eventHandlerList) {
            if (loopStartedCall(this, handler)) {
                // iterator.remove() is not supported.
                removeHandlers.add(handler);
            }
        }

        // Remove handlers that had exception in loopStarted.
        for (EventHandler handler : removeHandlers) {
            removeHandler(handler, eventHandlerList);
        }
    }

    protected void loopFinishedAllHandlers() {
        loopFinishedQuietly(highHandler);
        if (!mediumHandlers.isEmpty())
            mediumHandlers.forEach(Threads::loopFinishedQuietly);
    }

    /**
     * Main loop that dispatches HIGH and MEDIUM handlers until stopped.
     */
    private void runLoop() {
        int acceptHandlerModCount = EventLoopUtil.ACCEPT_HANDLER_MOD_COUNT;
        long lastTimerNS = 0;
        while (isStarted()) {
            throwExceptionIfClosed();

            loopStartNS = System.nanoTime();
            boolean busy =
                    highHandler == EventHandlers.NOOP
                            ? runAllMediumHandler()
                            : runAllHandlers();

            if (loopStartNS - lastTimerNS > TimeUnit.MILLISECONDS.toNanos(timerIntervalMS())) {
                lastTimerNS = loopStartNS;
                runTimerHandlers();
            }
            if (busy) {
                pauser.reset();
                /*
                 * This is used for preventing starvation for new event handlers.
                 * Each modulo, potentially new event handlers are added even though
                 * there might be other handlers that are busy.
                 */
                if (EventLoopUtil.IS_ACCEPT_HANDLER_MOD_COUNT && --acceptHandlerModCount <= 0) {
                    acceptNewHandlers();
                    acceptHandlerModCount = EventLoopUtil.ACCEPT_HANDLER_MOD_COUNT; // Re-arm
                }
            } else {
                if (acceptNewHandlers())
                    continue;

                runDaemonHandlers();
                // indicate the iteration is complete
                loopStartNS = NOT_IN_A_LOOP;
                pauser.pause();
            }
        }
    }

    protected long timerIntervalMS() {
        return Long.MAX_VALUE / 2;
    }

    protected void runTimerHandlers() {
        // Do nothing unless overridden
    }

    protected void runDaemonHandlers() {
        // Do nothing unless overridden
    }

    // Unrolled to avoid megamorphic call chains.
    @SuppressWarnings({"fallthrough", "DefaultNotLastCaseInSwitch", "java:S4524", "java:S1141"})
    private boolean runAllMediumHandler() {
        boolean busy = false;
        final EventHandler[] handlers = this.mediumHandlersArray;
        try {
            switch (handlers.length) {
                default:
                    for (int i = handlers.length - 1; i >= 4; i--) {
                        try {
                            busy |= handlers[i].action();
                        } catch (Exception e) {
                            handleExceptionMediumHandler(handlers[i], e);
                        }
                    }
                    // fallthrough.

                case 4:
                    try {
                        busy |= handlers[3].action();
                    } catch (Exception e) {
                        handleExceptionMediumHandler(handlers[3], e);
                    }
                    // fall through
                case 3:
                    try {
                        busy |= handlers[2].action();
                    } catch (Exception e) {
                        handleExceptionMediumHandler(handlers[2], e);
                    }
                    // fall through
                case 2:
                    try {
                        busy |= handlers[1].action();
                    } catch (Exception e) {
                        handleExceptionMediumHandler(handlers[1], e);
                    }
                    // fall through
                case 1: {
                    try {
                        busy |= handlers[0].action();
                    } catch (Exception e) {
                        handleExceptionMediumHandler(handlers[0], e);
                    }
                    break;
                }
                case 0:
                    break;

            }
        } catch (Throwable e) {
            Jvm.warn().on(getClass(), e);
        }
        return busy;
    }

    // Unrolled to reduce megamorphic calls and keep the JIT hot.
    @SuppressWarnings({"fallthrough", "DefaultNotLastCaseInSwitch"})
    protected boolean runAllHandlers() {
        boolean busy = false;
        final EventHandler[] handlers = this.mediumHandlersArray;
        try {
            // run HIGH handler
            busy |= callHighHandler();

            switch (handlers.length) {
                default:
                    for (int i = handlers.length - 1; i >= 4; i--) {
                        busy |= callHighHandler();
                        try {
                            busy |= handlers[i].action();
                        } catch (Exception e) {
                            handleExceptionMediumHandler(handlers[i], e);
                        }
                    }
                    // fallthrough.

                case 4:
                    busy |= callHighHandler();
                    try {
                        busy |= handlers[3].action();
                    } catch (Exception e) {
                        handleExceptionMediumHandler(handlers[3], e);
                    }
                    // fall through
                case 3:
                    busy |= callHighHandler();
                    try {
                        busy |= handlers[2].action();
                    } catch (Exception e) {
                        handleExceptionMediumHandler(handlers[2], e);
                    }
                    // fall through
                case 2:
                    busy |= callHighHandler();
                    try {
                        busy |= handlers[1].action();
                    } catch (Exception e) {
                        handleExceptionMediumHandler(handlers[1], e);
                    }
                    // fall through
                case 1: {
                    busy |= callHighHandler();
                    try {
                        busy |= handlers[0].action();
                    } catch (Exception e) {
                        handleExceptionMediumHandler(handlers[0], e);
                    }
                    break;
                }
                case 0:
                    break;

            }

            // run HIGH handler again
            busy |= callHighHandler();
        } catch (Throwable e) {
            Jvm.warn().on(getClass(), e);
        }
        return busy;
    }

    private boolean callHighHandler() {
        try {
            return highHandler.action();
        } catch (Exception e) {
            if (handle(this, highHandler, e)) {
                removeHighHandler();
            }
        }
        return true;
    }

   protected void removeHighHandler() {
       if (DEBUG_REMOVING_HANDLERS)
           Jvm.debug().on(getClass(), "Removing " + highHandler.priority() + " " + highHandler + " from " + this.name);
        Threads.loopFinishedQuietly(highHandler);
        Closeable.closeQuietly(highHandler);
        highHandler = EventHandlers.NOOP;
    }

    private void handleExceptionMediumHandler(EventHandler handler, Throwable t) {
        if (handle(this, handler, t)) {
            removeHandler(handler, mediumHandlers);
            updateMediumHandlersArray();
        }
    }

    protected boolean handle(EventLoop eventLoop, EventHandler handler, Throwable t) {
        if (!(t instanceof InvalidEventHandlerException)) {
            Jvm.warn().on(eventLoop.getClass(), "Exception thrown by handler " + handler, t);
            return false;
        }
        return true;
    }

    /**
     * This copy needs to be atomic
     * <p>
     * <a href="https://github.com/OpenHFT/Chronicle-Threads/issues/106">Chronicle-Threads/issues/106</a>
     */
    protected void updateMediumHandlersArray() {
        this.mediumHandlersArray = mediumHandlers.toArray(NO_EVENT_HANDLERS);
    }

    private boolean acceptNewHandlers() {
        boolean result = inbox.hasWork();
        if (result)
            inbox.drain(this::addNewHandler);
        if (newHandlers.isEmpty())
            return result;
        EventHandler handler;
        while (!inbox.isSealed() && !isStopped() && !isClosing() && (handler = newHandlers.poll()) != null) {
            addNewHandler(handler);
            result = true;
        }
        return result;
    }

    // The owner may have detached a batch immediately before shutdown.
    // Finish the unstarted tail with the other pending hand-offs.
    final boolean retireIfStopped(EventHandler handler) {
        if (isStopped() || isClosing() || inbox.isSealed()) {
            newHandlers.offer(handler);
            return true;
        }
        return false;
    }

    @SuppressWarnings("fallthrough")
    protected void addNewHandler(@NotNull final EventHandler handler) {
        final HandlerPriority t1 = handler.priority();
        if (retireIfStopped(handler))
            return;
        switch (t1.alias()) {
            case HIGH:
                if (updateHighHandler(handler)) {
                    break;
                } else {
                    Jvm.warn().on(getClass(), "Only one high handler supported was " + highHandler + ", treating " + handler + " as MEDIUM");
                    // fall through to MEDIUM
                }

            case REPLICATION:
            case CONCURRENT:
            case DAEMON:
            case MEDIUM: {
                if (!mediumHandlers.contains(handler)) {
                    clearUsedByThread(handler);
                    eventLoopQuietly(parent != null ? parent : this, handler);
                    mediumHandlers.add(handler);
                    updateMediumHandlersArray();
                }
                break;
            }

            case MONITOR:
                if (parent != null) {
                    Jvm.warn().on(getClass(), "Handler " + handler.getClass() + " ignored");
                    return;
                }

            case BLOCKING:
            case TIMER:
            default:
                throw new IllegalArgumentException("Cannot add a " + handler.priority() + " task to a busy waiting thread");
        }

        if (thread == Thread.currentThread()) {
            if (loopStartedCall(this, handler)) {
                if (handler == this.highHandler) {
                    removeHighHandler();
                } else {
                    removeHandler(handler, mediumHandlers);
                    updateMediumHandlersArray();
                }
            }
        }
    }

    /**
     * This check/assignment needs to be atomic
     */
    protected boolean updateHighHandler(@NotNull EventHandler handler) {
        if (highHandler == EventHandlers.NOOP || highHandler == handler) {
            eventLoopQuietly(parent != null ? parent : this, handler);
            highHandler = handler;
            return true;
        }
        return false;
    }

    @Override
    public void dumpRunningState(@NotNull final String message, @NotNull final BooleanSupplier finalCheck) {
        final Thread threadSnapshot = this.thread;
        if (threadSnapshot == null || !Jvm.isPerfEnabled(getClass()))
            return;
        final StringBuilder out = new StringBuilder(message);
        final int messageIndex = out.length();
        final long startTimeNanos = System.nanoTime();
        Jvm.trimStackTrace(out, threadSnapshot.getStackTrace());

        if (!finalCheck.getAsBoolean()) {
            // Previously, we did not log anything when finalCheck failed, leading to surprises when loop block monitor
            // detected pauses but a slow getStackTrace() meant the warning was not logged.
            // Better to log that a blockage was found (and that the user has paid for a slow getStackTrace())
            final long timeToTakeStackTraceMillis = (System.nanoTime() - startTimeNanos) / 1_000_000;
            out.setLength(messageIndex);
            out.append(" An accurate stack trace could not be determined (capturing the stack trace took ")
                    .append(timeToTakeStackTraceMillis)
                    .append("ms)");
        }
        Jvm.perf().on(getClass(), out.toString());
    }

    public int nonDaemonHandlerCount() {
        return (highHandler == EventHandlers.NOOP ? 0 : 1) +
                mediumHandlers.size();
    }

    public int handlerCount() {
        return nonDaemonHandlerCount();
    }

    protected void closeAllHandlers() {
        Closeable.closeQuietly(highHandler);
        closeAll(mediumHandlers);
        newHandlers.forEach(Closeable::closeQuietly);
    }

    public void dumpRunningHandlers() {
        final int handlerCount = handlerCount();
        if (handlerCount <= 0)
            return;
        final List<EventHandler> collect = Stream.of(Collections.singletonList(highHandler), mediumHandlers)
                .flatMap(List::stream)
                .filter(e -> e != EventHandlers.NOOP)
                .filter(Closeable.class::isInstance)
                .collect(Collectors.toList());
        if (collect.isEmpty())
            return;
        Jvm.debug().on(getClass(), "Handlers still running after being closed, handlerCount=" + handlerCount);
        collect.forEach(h -> Jvm.debug().on(getClass(), "\t" + h));
    }

    @Override
    public boolean isAlive() {
        final Thread threadSnapshot = this.thread;
        return threadSnapshot != null && threadSnapshot.isAlive();
    }

    @Override
    protected void performClose() {
        try {
            super.performClose();
        } finally {
            inbox.closeWhenIdle(this::releaseHandlers);
        }
    }

    // Pending hand-offs can own resources released only by loopFinished.
    private void finishPending() {
        newHandlers.forEach(Threads::loopFinishedQuietly);
        pendingFinished = true;
    }

    private void releaseHandlers() {
        // Stop can overtake submission while the pre-start installer is in a
        // callback, or shutdownNow can cancel the worker before run() begins.
        // The last inbox user owns this fallback, so it cannot race run().
        if (!pendingFinished) {
            inbox.drainSealed(newHandlers::offer);
            if (stoppedAfterStart)
                finishPending();
        }
        closeAllHandlers();
        highHandler = EventHandlers.NOOP;
        mediumHandlers.clear();
        updateMediumHandlersArray();
        newHandlers.clear();
    }

    private void shutdownService() {
        LockSupport.unpark(thread);
        if (privateGroup || thread == Thread.currentThread()) {
            service.shutdownNow();
            return;
        }

        Threads.shutdown(service, daemon);
        // run() sets the volatile field to null when the loop thread exits, which can happen at any
        // point in the wait below, so read the field once.
        final Thread thread = this.thread;
        if (thread != null && thread != Thread.currentThread())
            awaitShutdownThreadExit(thread);
    }

    private void awaitShutdownThreadExit(Thread loopThread) {
        long startTimeMillis = System.currentTimeMillis();
        long waitUntilMs = startTimeMillis;
        loopThread.interrupt();

        for (int i = 1; i <= 50; i++) {
            if (!loopThread.isAlive())
                break;
            // we do this loop below to protect from Jvm.pause not pausing for as long as it should
            waitUntilMs += i;
            while (System.currentTimeMillis() < waitUntilMs)
                Jvm.pause(i);

            if (i == 35 || i == 50) {
                final StringBuilder sb = new StringBuilder();
                long ms = System.currentTimeMillis() - startTimeMillis;
                sb.append(name).append(": Shutting down thread is executing after ").
                        append(ms).append("ms ").append(loopThread)
                        .append(", " + "handlerCount=").append(nonDaemonHandlerCount());
                Jvm.trimStackTrace(sb, loopThread.getStackTrace());
                Jvm.warn().on(getClass(), sb.toString());
                dumpRunningHandlers();
            }
        }
    }

    @Override
    public boolean runsInsideCoreLoop() {
        return isRunningOnThread(Thread.currentThread()); // false if called before run()
    }

    @Override
    public boolean isRunningOnThread(Thread thread) {
        return this.thread == thread;
    }
}
