/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.threads;

import net.openhft.chronicle.core.Jvm;
import net.openhft.chronicle.core.threads.EventHandler;
import net.openhft.chronicle.core.threads.EventLoop;
import net.openhft.chronicle.core.threads.InvalidEventHandlerException;
import org.jetbrains.annotations.NotNull;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;

import static net.openhft.chronicle.core.io.Closeable.closeQuietly;
import static net.openhft.chronicle.threads.Threads.*;

/**
 * Event loop suited for I/O or other long running tasks.
 * Each handler is executed on its own thread.
 *
 * <p>The {@link Pauser} supplied at construction is used to create a fresh
 * instance for every handler thread.  Idle handlers therefore pause
 * independently of one another.</p>
 *
 * <p>Calling {@link #start()} launches a thread for each added handler.
 * When {@link #stop()} is invoked those threads are interrupted and the
 * executor service is shut down.</p>
 *
 * <p>Handlers with priorities other than
 * {@link net.openhft.chronicle.core.threads.HandlerPriority#BLOCKING}
 * are accepted but treated the same as blocking handlers.</p>
 */
public class BlockingEventLoop extends AbstractLifecycleEventLoop implements EventLoop {

    @NotNull
    private transient final EventLoop parent;
    @NotNull
    private transient final ExecutorService service;
    // Runtime state excluded from Chronicle Wire marshalling.
    @SuppressWarnings("java:S2065")
    private final transient HandlerInbox inbox = new HandlerInbox();
    @SuppressWarnings("java:S2065")
    private transient boolean startedHandlers;
    private final List<EventHandler> handlers = new CopyOnWriteArrayList<>();
    private final List<Runner> runners = new CopyOnWriteArrayList<>();
    private final NamedThreadFactory threadFactory;
    private final Supplier<Pauser> pauserSupplier;

    public BlockingEventLoop(@NotNull final EventLoop parent,
                             @NotNull final String name,
                             @NotNull final Supplier<Pauser> pauser) {
        super(name);
        this.parent = parent;
        this.threadFactory = new NamedThreadFactory(name, null, null, true);
        this.service = Executors.newCachedThreadPool(threadFactory);
        this.pauserSupplier = pauser;
    }

    public BlockingEventLoop(@NotNull final String name) {
        super(name);
        this.parent = this;
        this.threadFactory = new NamedThreadFactory(name, null, null, true);
        this.service = Executors.newCachedThreadPool(threadFactory);
        this.pauserSupplier = Pauser::balanced;
    }

    /**
     * Registers a new handler.  Every call spawns another thread for the
     * handler.
     * <p>Priorities other than
     * {@link net.openhft.chronicle.core.threads.HandlerPriority#BLOCKING}
     * are permitted but are not treated specially.</p>
     *
     * @param handler to execute
     */
    @Override
    public void addHandler(@NotNull final EventHandler handler) {
        rejectIfStopped();
        if (DEBUG_ADDING_HANDLERS)
            Jvm.debug().on(getClass(), "Adding " + handler.priority() + " " + handler + " to " + this.name);
        inbox.offer(this, handler);
        inbox.signal(this::updateHandlers);
    }

    @Override
    protected void performStart() {
        inbox.signal(this::updateHandlers);
    }

    private void updateHandlers() {
        if (!startedHandlers && isStarted()) {
            startedHandlers = true;
            handlers.forEach(this::startHandler);
        }
        inbox.drain(this::register);
    }

    private void register(EventHandler handler) {
        eventLoopQuietly(parent, handler);
        handlers.add(handler);
        if (startedHandlers)
            startHandler(handler);
    }

    private void startHandler(final EventHandler handler) {
        if (!isStarted())
            return;
        Runner runner = null;
        boolean failed = true;
        try {
            runner = new Runner(handler, pauserSupplier.get());
            runners.add(runner);
            service.execute(runner);
            failed = false;
        } catch (RuntimeException e) {
            if (!service.isShutdown()) {
                closeQuietly(handler);
                Jvm.warn().on(getClass(), e);
            }
        } finally {
            if (failed) {
                if (runner != null)
                    runners.remove(runner);
                if (!service.isShutdown())
                    handlers.remove(handler);
            }
        }
    }

    @Override
    public void unpause() {
        runners.forEach(Runner::unpause);
        unpark(service);
    }

    @Override
    protected void performStopFromNew() {
        shutdownExecutorService();
    }

    @Override
    protected void performStopFromStarted() {
        shutdownExecutorService();
    }

    private void shutdownExecutorService() {
        /*
         * It's necessary for blocking handlers to be interrupted, so they abort what they're
         * doing and run to completion immediately.
         */
        inbox.seal();
        service.shutdownNow();
        unpause();
        if (!isRunningOnThread(Thread.currentThread()))
            Threads.shutdown(service);
    }

    @Override
    public boolean isAlive() {
        return !service.isShutdown();
    }

    @Override
    protected void performClose() {
        super.performClose();
        inbox.closeWhenIdle(() -> {
            inbox.closePending();
            closeQuietly(handlers);
            handlers.clear();
            runners.clear();
        });
    }

    @Override
    public String toString() {
        return "BlockingEventLoop{" +
                "name=" + name +
                '}';
    }

    @Override
    public boolean isRunningOnThread(Thread thread) {
        // Descending indices tolerate removals without allocating an iterator.
        for (int i = runners.size() - 1; i >= 0; i--) {
            final Runner runner;
            try {
                runner = runners.get(i);
            } catch (IndexOutOfBoundsException ignored) {
                // A runner completed and shrank the list before get(i).
                continue;
            }
            if (thread == runner.thread()) {
                return true;
            }
        }
        return false;
    }

    private final class Runner implements Runnable {
        private final EventHandler handler;
        private final Pauser pauser;
        private boolean endedGracefully = false;
        private transient volatile Thread thread = null;

        public Runner(final EventHandler handler, Pauser pauser) {
            this.handler = handler;
            this.pauser = pauser;
        }

        @Override
        public void run() {
            if (!inbox.enter())
                return;
            try {
                runHandler();
            } finally {
                runners.remove(this);
                inbox.exit();
            }
        }

        private void runHandler() {
            thread = Thread.currentThread();
            if (!isStarted())
                return;
            try {
                handler.loopStarted();

                while (isStarted()) {
                    if (handler.action())
                        pauser.reset();
                    else
                        pauser.pause();
                }
                endedGracefully = true;
            } catch (InvalidEventHandlerException e) {
                // expected and logged below.
            } catch (Throwable t) {
                if (!isClosed())
                    Jvm.warn().on(handler.getClass(), asString(handler) + " threw ", t);

            } finally {
                if (Jvm.isDebugEnabled(handler.getClass()))
                    Jvm.debug().on(handler.getClass(), "handler " + asString(handler) + " done.");
                loopFinishedQuietly(handler);
                if (!endedGracefully) {
                    // remove handler for clarity when debugging
                    if (DEBUG_REMOVING_HANDLERS)
                        Jvm.debug().on(getClass(), "Removing " + handler.priority() + " " + handler);
                    handlers.remove(handler);
                    closeQuietly(handler);
                }
            }
        }

        private String asString(final Object handler) {
            return Integer.toHexString(System.identityHashCode(handler));
        }

        public void unpause() {
            pauser.unpause();
        }

        public Thread thread() {
            return thread;
        }
    }
}
