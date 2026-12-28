/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.threads;

import net.openhft.chronicle.core.Jvm;
import net.openhft.chronicle.core.io.AbstractCloseable;
import net.openhft.chronicle.core.io.Closeable;
import net.openhft.chronicle.core.threads.EventHandler;
import net.openhft.chronicle.core.threads.EventLoop;
import net.openhft.chronicle.core.threads.HandlerPriority;
import net.openhft.chronicle.core.threads.InvalidEventHandlerException;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static net.openhft.chronicle.threads.Threads.eventLoopQuietly;
import static net.openhft.chronicle.threads.Threads.loopStartedCall;

/**
 * Event loop built on {@link MediumEventLoop}.
 * <p>
 * In addition to the HIGH and MEDIUM priorities handled by the parent class it
 * provides queues for {@link HandlerPriority#TIMER} and
 * {@link HandlerPriority#DAEMON} tasks. TIMER handlers are polled at a fixed
 * interval and DAEMON handlers run when the loop is otherwise idle.
 */
public class VanillaEventLoop extends MediumEventLoop {
    public static final Set<HandlerPriority> ALLOWED_PRIORITIES =
            Collections.unmodifiableSet(
                    EnumSet.of(HandlerPriority.HIGH,
                            HandlerPriority.MEDIUM,
                            HandlerPriority.TIMER,
                            HandlerPriority.DAEMON));
    private final List<EventHandler> timerHandlers = new CopyOnWriteArrayList<>();
    private final List<EventHandler> daemonHandlers = new CopyOnWriteArrayList<>();
    private final long timerIntervalMS;
    private final Set<HandlerPriority> priorities;

    /**
     * Creates a VanillaEventLoop.
     *
     * @param parent          optional parent loop, may be {@code null}
     * @param name            name of the worker thread
     * @param pauser          strategy used when the loop is idle
     * @param timerIntervalMS delay between TIMER polls in milliseconds;
     *                        {@code Long.MAX_VALUE} causes a check every cycle
     * @param daemon          whether the worker thread is a daemon
     * @param binding         CPU affinity description such as "any" or "1"
     * @param priorities      set of allowed priorities for {@link #addHandler}
     */
    public VanillaEventLoop(@Nullable final EventLoop parent,
                            final String name,
                            final Pauser pauser,
                            final long timerIntervalMS,
                            final boolean daemon,
                            final String binding,
                            final Set<HandlerPriority> priorities) {
        this(parent, name, pauser, timerIntervalMS, daemon, binding, priorities, new HandlerInbox());
    }

    // Package-private overload sharing the caller's HandlerInbox during lazy EventGroup creation.
    @SuppressWarnings("java:S107")
    VanillaEventLoop(@Nullable EventLoop parent, String name, Pauser pauser, long timerIntervalMS,
                     boolean daemon, String binding, Set<HandlerPriority> priorities, HandlerInbox inbox) {
        super(parent, name, pauser, daemon, binding, inbox);
        this.timerIntervalMS = timerIntervalMS;
        this.priorities = priorities.isEmpty()
                ? EnumSet.noneOf(HandlerPriority.class)
                : EnumSet.copyOf(priorities);
    }

    private static void clearUsedByThread(@NotNull EventHandler handler) {
        if (handler instanceof AbstractCloseable)
            ((AbstractCloseable) handler).singleThreadedCheckReset();
    }

    @NotNull
    @Override
    public String toString() {
        return "VanillaEventLoop{" +
                "name='" + name + '\'' +
                ", parent=" + parent +
                ", service=" + service +
                ", highHandler=" + highHandler +
                ", mediumHandlers=" + mediumHandlers +
                ", timerHandlers=" + timerHandlers +
                ", daemonHandlers=" + daemonHandlers +
                ", newHandlers=" + newHandlers +
                ", pauser=" + pauser +
                '}';
    }

    @Override
    public void addHandler(@NotNull final EventHandler handler) {
        rejectIfStopped();

        final HandlerPriority priority = handler.priority();
        if (DEBUG_ADDING_HANDLERS)
            Jvm.debug().on(getClass(), "Adding " + priority + " " + handler + " to " + this.name);
        if (!priorities.contains(priority))
            throw new IllegalStateException(name() + ": Unexpected priority " + priority + " for " + handler + " allows " + priorities);
        addHandlerInternal(handler);
    }

    @Override
    protected void loopStartedAllHandlers() {
        super.loopStartedAllHandlers();
        loopStartedForHandlerList(timerHandlers);
        loopStartedForHandlerList(daemonHandlers);
    }

    @Override
    protected void loopFinishedAllHandlers() {
        super.loopFinishedAllHandlers();
        finishHandlers(timerHandlers);
        finishHandlers(daemonHandlers);
    }

    @Override
    protected long timerIntervalMS() {
        return timerIntervalMS;
    }

    @Override
    protected void runTimerHandlers() {
        runAllHandlers(timerHandlers);
    }

    @Override
    protected void runDaemonHandlers() {
        runAllHandlers(daemonHandlers);
    }

    private static void finishHandlers(List<EventHandler> handlers) {
        if (!handlers.isEmpty())
            handlers.forEach(Threads::loopFinishedQuietly);
    }

    private void runAllHandlers(List<EventHandler> handlers) {
        int index = 0;
        while (index < handlers.size()) {
            if (!runHandler(handlers, index))
                index++;
        }
    }

    // A removed handler shifts the next entry into the current slot.
    @SuppressWarnings("java:S1181") // Route every handler failure through the configured loop exception handler.
    private boolean runHandler(List<EventHandler> handlers, int index) {
        EventHandler handler = null;
        try {
            handler = handlers.get(index);
            handler.action();
        } catch (InvalidEventHandlerException e) {
            removeHandler(handler, handlers);
            return true;
        } catch (Throwable e) {
            if (handle(this, handler, e)) {
                removeHandler(handler, handlers);
                return true;
            }
        }
        return false;
    }

    /**
     * Routes new handlers to the appropriate queue. TIMER handlers are placed
     * in {@code timerHandlers} and DAEMON handlers go to {@code daemonHandlers}.
     */
    @SuppressWarnings("fallthrough")
    @Override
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

            case MEDIUM:
                if (!mediumHandlers.contains(handler)) {
                    clearUsedByThread(handler);
                    eventLoopQuietly(parent != null ? parent : this, handler);
                    // Do not run priority callbacks under CopyOnWriteArrayList.sort's lock.
                    int index = 0;
                    while (index < mediumHandlers.size() && mediumHandlers.get(index).priority().compareTo(t1) >= 0)
                        index++;
                    mediumHandlers.add(index, handler);
                    updateMediumHandlersArray();
                }
                break;

            case TIMER:
                if (!timerHandlers.contains(handler)) {
                    clearUsedByThread(handler);
                    eventLoopQuietly(parent != null ? parent : this, handler);
                    timerHandlers.add(handler);
                }
                break;

            case DAEMON:
                if (!daemonHandlers.contains(handler)) {
                    clearUsedByThread(handler);
                    eventLoopQuietly(parent != null ? parent : this, handler);
                    daemonHandlers.add(handler);
                }
                break;

            default:
                throw new IllegalArgumentException("Cannot add a " + handler.priority() + " task to a busy waiting thread");
        }

        if (thread == Thread.currentThread()) {
            if (loopStartedCall(this, handler)) {
                if (handler == this.highHandler) {
                    removeHighHandler();
                } else {
                    if (mediumHandlers.contains(handler))
                        removeHandler(handler, mediumHandlers);
                    else if (timerHandlers.contains(handler))
                        removeHandler(handler, timerHandlers);
                    else if (daemonHandlers.contains(handler))
                        removeHandler(handler, daemonHandlers);
                }
            }
        }
    }

    @Override
    public int handlerCount() {
        return nonDaemonHandlerCount() + daemonHandlers.size() + timerHandlers.size();
    }

    @Override
    protected void closeAllHandlers() {
        closeAll(daemonHandlers);
        closeAll(timerHandlers);
        super.closeAllHandlers();
        daemonHandlers.clear();
        timerHandlers.clear();
    }

    @Override
    public void dumpRunningHandlers() {
        final int handlerCount = handlerCount();
        if (handlerCount <= 0)
            return;
        final List<EventHandler> collect = Stream.of(Collections.singletonList(highHandler), mediumHandlers, daemonHandlers, timerHandlers)
                .flatMap(List::stream)
                .filter(e -> e != EventHandlers.NOOP)
                .filter(Closeable.class::isInstance)
                .collect(Collectors.toList());
        if (collect.isEmpty())
            return;
        Jvm.debug().on(getClass(), "Handlers still running after being closed, handlerCount=" + handlerCount);
        collect.forEach(h -> Jvm.debug().on(getClass(), "\t" + h));
    }
}
