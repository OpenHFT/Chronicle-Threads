/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.threads;

import net.openhft.chronicle.core.Jvm;
import net.openhft.chronicle.core.io.ClosedIllegalStateException;
import net.openhft.chronicle.core.threads.EventHandler;
import net.openhft.chronicle.core.threads.EventLoop;
import net.openhft.chronicle.core.threads.HandlerPriority;
import net.openhft.chronicle.threads.internal.EventLoopStateRenderer;
import net.openhft.chronicle.threads.internal.EventLoopThreadHolder;
import net.openhft.chronicle.threads.internal.ThreadMonitorHarness;
import org.jetbrains.annotations.NotNull;

import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static java.lang.String.format;
import static net.openhft.chronicle.core.io.Closeable.closeQuietly;

/**
 * Coordinates a set of child event loops and routes handlers to them by
 * {@link HandlerPriority priority}. The constructor allocates the monitor and,
 * when required, the core and blocking loops. Replication and concurrent loops
 * are created lazily when handlers with those priorities are installed.
 * <p>
 * The recommended way to create an instance is via {@link EventGroupBuilder}.
 * The builder defaults to daemon threads, a balanced pauser and a number of
 * concurrent loops equal to {@link #CONC_THREADS}. Monitoring is enabled by
 * default and can be disabled with the system property
 * {@code disableLoopBlockMonitor=true}.
 * <p>
 * {@link #start()} starts all current child loops and waits for the core (or
 * monitor when no core exists) to become alive. {@link #stop()} stops the loops
 * and waits for them to finish. Loops are not expected to be restarted once
 * stopped.
 * <p>
 * Handlers installed via {@link #addHandler(EventHandler)} are routed to the
 * appropriate child loop. Unsupported priorities cause an
 * {@link IllegalArgumentException}.
 * <p>
 * Example:
 * <pre>
 * EventGroup eg = EventGroup.builder()
 *         .withName("example")
 *         .build();
 * eg.start();
 * </pre>
 */
public class EventGroup
        extends AbstractLifecycleEventLoop
        implements EventLoop {

    public static final int CONC_THREADS = Jvm.getInteger("eventGroup.conc.threads",
            Jvm.getInteger("CONC_THREADS", Math.max(1, Runtime.getRuntime().availableProcessors() / 4)));
    private static final int REPLICATION_SLOT = -1;
    private static final long REPLICATION_MONITOR_INTERVAL_MS = Jvm.getLong("REPLICATION_MONITOR_INTERVAL_MS", 500L);
    private static final long MONITOR_INTERVAL_MS = Jvm.getLong("MONITOR_INTERVAL_MS", 100L);
    static final Integer REPLICATION_EVENT_PAUSE_TIME = Jvm.getInteger("replicationEventPauseTime", 20);
    // Requesting a yielding pauser should not dispatch timer handlers on every loop iteration.
    static final int REPLICATION_TIMER_INTERVAL_MS = REPLICATION_EVENT_PAUSE_TIME == 0 && YieldingPauser.YIELD_AT_ZERO
            ? 1 : REPLICATION_EVENT_PAUSE_TIME;
    private static final boolean ENABLE_LOOP_BLOCK_MONITOR = !Jvm.getBoolean("disableLoopBlockMonitor");
    private static final long WAIT_TO_START_MS = Jvm.getInteger("eventGroup.wait.to.start.ms", 2_000);
    private final AtomicInteger counter = new AtomicInteger();
    @NotNull
    private final MonitorEventLoop monitor;
    private final MediumEventLoop core;
    private final BlockingEventLoop blocking;
    @NotNull
    private final Pauser pauser;
    @NotNull
    private final Supplier<Pauser> concPauserSupplier;
    private final String concBinding;
    private final String bindingReplication;
    private final Set<HandlerPriority> priorities;
    @NotNull
    private final List<VanillaEventLoop> concThreads = new CopyOnWriteArrayList<>();
    private final boolean daemon;

    private final Pauser replicationPauser;
    // Published once on lazy creation via volatile reference write.
    @SuppressWarnings("java:S3077")
    private volatile VanillaEventLoop replication;
    // Runtime state excluded from Chronicle Wire marshalling.
    @SuppressWarnings("java:S2065")
    private final transient HandlerInbox replicationInbox = new HandlerInbox();
    @SuppressWarnings("java:S2065")
    private final transient List<HandlerInbox> concurrentInboxes = new ArrayList<>();

    @Deprecated(/* Instead use EventGroupBuilder. TODO: make package-private and undeprecate in x.28, as only EventGroupBuilder should be using */)
    @SuppressWarnings({"this-escape", "deprecation"})
    public EventGroup(final boolean daemon,
                      @NotNull final Pauser pauser,
                      final Pauser replicationPauser,
                      final String binding,
                      final String bindingReplication,
                      @NotNull final String name,
                      final int concThreadsNum,
                      final String concBinding,
                      @NotNull final Supplier<Pauser> concPauserSupplier,
                      final Set<HandlerPriority> priorities,
                      @NotNull final Supplier<Pauser> blockingPauserSupplier) {
        super(name);
        this.daemon = daemon;
        this.pauser = pauser;
        this.replicationPauser = replicationPauser;
        this.concBinding = concBinding;
        this.concPauserSupplier = concPauserSupplier;
        this.bindingReplication = bindingReplication;
        this.priorities = copyPriorities(priorities);
        List<Object> closeable = new ArrayList<>();
        try {
            final Set<HandlerPriority> corePriorities = this.priorities.stream()
                    .filter(VanillaEventLoop.ALLOWED_PRIORITIES::contains)
                    .collect(Collectors.toSet());
            core = !corePriorities.isEmpty()
                    ? corePriorities.equals(EnumSet.of(HandlerPriority.MEDIUM))
                    ? new MediumEventLoop(this, nameWithSlash() + "core-event-loop", pauser, daemon, binding)
                    : new VanillaEventLoop(this, nameWithSlash() + "core-event-loop", pauser, 1, daemon, binding, this.priorities)
                    : null;
            closeable.add(core);
            monitor = new MonitorEventLoop(this, nameWithSlash() + "~monitor",
                    Pauser.millis(Integer.getInteger("monitor.interval", 10)));
            closeable.add(monitor);
            if (core != null) {
                monitor.addHandler(PauserMonitorFactory.load().pauserMonitor(pauser, nameWithSlash() + "core-pauser", 300));
                long samplerMicros = Integer.getInteger("sampler.micros", 0);
                if (pauser instanceof TimingPauser && samplerMicros > 0)
                    setupTimeLimitMonitor(samplerMicros * 1000, core::loopStartNS);
            }
            blocking = this.priorities.contains(HandlerPriority.BLOCKING) ? new BlockingEventLoop(this, nameWithSlash() + "blocking-event-loop", blockingPauserSupplier) : null;
            closeable.add(blocking);
            if (this.priorities.contains(HandlerPriority.CONCURRENT))
                IntStream.range(0, concThreadsNum).forEach(i -> {
                    concThreads.add(null);
                    concurrentInboxes.add(new HandlerInbox());
                });

            singleThreadedCheckDisabled(true);

            closeable.clear();
        } finally {
            closeQuietly(closeable);
        }
    }

    static EnumSet<HandlerPriority> copyPriorities(Set<HandlerPriority> priorities) {
        Objects.requireNonNull(priorities, "priorities");
        EnumSet<HandlerPriority> copy = EnumSet.noneOf(HandlerPriority.class);
        copy.addAll(priorities);
        return copy;
    }

    /**
     * Create an EventGroup builder
     *
     * @return A new {@link EventGroupBuilder}
     */
    public static EventGroupBuilder builder() {
        return EventGroupBuilder.builder();
    }

    private VanillaEventLoop child(int slot) {
        return slot == REPLICATION_SLOT ? replication : concThreads.get(slot);
    }

    private void addToChild(int slot, EventHandler handler) {
        VanillaEventLoop loop = child(slot);
        if (loop != null) {
            loop.addHandler(handler);
            return;
        }

        HandlerInbox inbox = slot == REPLICATION_SLOT ? replicationInbox : concurrentInboxes.get(slot);
        // Only the first offer can see an empty inbox before publication. The
        // child consumes this very inbox, so there is no second hand-off to lose.
        boolean first = inbox.offer(this, handler);
        loop = child(slot);
        if (loop != null) {
            loop.handlerOffered();
        } else if (first) {
            createChild(slot, inbox);
        }
    }

    @SuppressWarnings("deprecation")
    private void createChild(int slot, HandlerInbox inbox) {
        boolean replicating = slot == REPLICATION_SLOT;
        String childName = nameWithSlash() + (replicating ? "replication-event-loop" : "conc-event-loop-" + slot);
        VanillaEventLoop loop;
        Pauser childPauser;
        try {
            childPauser = replicating ? replicationPauser() : Objects.requireNonNull(concPauserSupplier.get());
            loop = new VanillaEventLoop(this, childName, childPauser, REPLICATION_TIMER_INTERVAL_MS, daemon,
                    replicating ? bindingReplication : concBinding, replicating
                    ? EnumSet.of(HandlerPriority.REPLICATION, HandlerPriority.REPLICATION_TIMER)
                    : EnumSet.of(HandlerPriority.CONCURRENT), inbox);
        } catch (RuntimeException failure) {
            // Other producers may already have returned. All accepted entries
            // remain ours, including the one that claimed construction.
            inbox.closePending();
            Jvm.warn().on(getClass(), "Could not create " + childName, failure);
            return;
        }

        if (replicating)
            replication = loop;
        else
            concThreads.set(slot, loop);

        startOrRetireChild(loop, childPauser, childName);
    }

    private void startOrRetireChild(VanillaEventLoop loop, Pauser childPauser, String childName) {
        // Publish before checking stop. Either the stop snapshot sees this
        // child, or the creator observes shutdown and retires it here.
        if (isStopped() || isClosing()) {
            loop.stop();
            if (isClosing())
                loop.close();
            return;
        }
        try {
            if (isStarted())
                loop.start();
            else
                loop.handlerOffered();
            addThreadMonitoring(REPLICATION_MONITOR_INTERVAL_MS, loop);
            monitor.addHandler(PauserMonitorFactory.load().pauserMonitor(childPauser, childName + " pauser", 300));
        } catch (RuntimeException failure) {
            if (!isStopped() && !isClosing())
                Jvm.warn().on(getClass(), "Could not start or monitor " + childName, failure);
        }
    }

    private Pauser replicationPauser() {
        return replicationPauser != null ? replicationPauser : Pauser.balancedUpToMillis(REPLICATION_EVENT_PAUSE_TIME);
    }

    private void addThreadMonitoring(long intervalMs, CoreEventLoop loop) {
        if (ENABLE_LOOP_BLOCK_MONITOR)
            monitor.addHandler(new ThreadMonitorHarness(new EventLoopThreadHolder(
                    TimeUnit.NANOSECONDS.convert(intervalMs, TimeUnit.MILLISECONDS), loop)));
    }

    @Override
    public void unpause() {
        pauser.unpause();
        if (replication != null)
            replication.unpause();
    }

    /**
     * Installs the handler on the child loop that matches its
     * {@link HandlerPriority}. Handlers may be added before or after the
     * group is started. Priority to loop mapping is as follows:
     * <ul>
     * <li>{@link HandlerPriority#MONITOR} - monitor loop</li>
     * <li>{@link HandlerPriority#HIGH}, {@link HandlerPriority#MEDIUM},
     * {@link HandlerPriority#TIMER} and {@link HandlerPriority#DAEMON} - core loop</li>
     * <li>{@link HandlerPriority#BLOCKING} - blocking loop</li>
     * <li>{@link HandlerPriority#REPLICATION} and
     * {@link HandlerPriority#REPLICATION_TIMER} - replication loop</li>
     * <li>{@link HandlerPriority#CONCURRENT} - one of the concurrent loops</li>
     * </ul>
     * If the relevant loop was not configured an {@link IllegalStateException}
     * is thrown. Unknown priorities result in an
     * {@link IllegalArgumentException}.
     */
    @Override
    public void addHandler(@NotNull final EventHandler handler) {
        rejectIfStopped();

        HandlerPriority t1 = handler.priority();
        rejectIfStopped();
        switch (t1) {
            case MONITOR:
                monitor.addHandler(handler);
                break;

            case HIGH:
            case MEDIUM:
            case TIMER:
            case DAEMON:
                if (core == null)
                    throw new IllegalStateException("Cannot add " + t1 + " " + handler + " to " + name);
                core.addHandler(handler);
                break;

            case BLOCKING:
                if (blocking == null)
                    throw new IllegalStateException("Cannot add BLOCKING " + handler + " to " + name);
                blocking.addHandler(handler);
                break;

            // used only for replication, this is so replication can run in its own thread
            case REPLICATION:
            case REPLICATION_TIMER:
                if (t1 == HandlerPriority.REPLICATION && !priorities.contains(HandlerPriority.REPLICATION))
                    throw new IllegalStateException("Cannot add REPLICATION " + handler + " to " + name);

                if (t1 == HandlerPriority.REPLICATION_TIMER && !priorities.contains(HandlerPriority.REPLICATION_TIMER))
                    throw new IllegalStateException("Cannot add REPLICATION_TIMER " + handler + " to " + name);

                addToChild(REPLICATION_SLOT, handler);
                break;

            case CONCURRENT: {
                if (concThreads.isEmpty())
                    throw new IllegalStateException("Cannot add CONCURRENT " + handler + " to " + name);
                addToChild(Math.floorMod(counter.getAndIncrement(), concThreads.size()), handler);
                break;
            }

            default:
                throw new IllegalArgumentException("Unknown priority " + handler.priority());
        }
    }

    /**
     * Adds a monitor that logs a stack trace if the core loop runs longer than
     * the supplied time limit. The {@code timeOfStart} supplier should return
     * the time the action began in nano-seconds.
     */
    public void setupTimeLimitMonitor(final long timeLimitNS, final LongSupplier timeOfStart) {
        throwExceptionIfClosed();

        // to cleanly shut down the runner, we cannot rely on Thread.interrupt as it
        // can cause nasty exceptions to bubble up from the guts of CQ
        addTimingMonitor(
                name + "-monitor",
                timeLimitNS,
                timeOfStart,
                core::thread);
    }

    /**
     * Installs a {@link ThreadMonitor} on the monitor loop to observe a thread
     * for long running tasks.
     */
    public void addTimingMonitor(final String description,
                                 final long timeLimitNS,
                                 final LongSupplier timeSupplier,
                                 final Supplier<Thread> threadSupplier) {
        addHandler(ThreadMonitors.forThread(description, timeLimitNS, timeSupplier, threadSupplier));
    }

    /**
     * A concurrent shutdown cancels startup. On failure, stop any children
     * already started and preserve the original failure for the caller.
     */
    @Override
    @SuppressWarnings("java:S1181") // Roll back even for errors and rethrown checked timeouts.
    protected void performStart() {
        try {
            startChildren();
        } catch (Throwable failure) {
            if ((failure instanceof ClosedIllegalStateException || failure instanceof RejectedExecutionException)
                    && (isStopped() || isClosing()))
                return;
            try {
                stop();
            } catch (Throwable stopFailure) {
                if (stopFailure != failure)
                    failure.addSuppressed(stopFailure);
            }
            throw failure;
        }
    }

    private void startChildren() {
        if (core != null) {
            core.start();
            // A pre-start eventLoop callback may itself start the group.
            if (!core.installingOnCurrentThread())
                waitToStart(core);
        }
        if (!isStarted() || isClosing())
            return;

        if (blocking != null)
            blocking.start();

        if (replication != null)
            replication.start();

        for (VanillaEventLoop concThread : concThreads) {
            if (concThread != null)
                concThread.start();
        }

        monitor.start();
        // this checks that the core threads have stalled
        if (core != null && isStarted())
            addThreadMonitoring(MONITOR_INTERVAL_MS, core);

        if (core == null || !core.installingOnCurrentThread())
            waitToStart(this);
    }

    private void waitToStart(EventLoop waitfor) {
        waitToStart(waitfor, Pauser.sleepy());
    }

    void waitToStart(EventLoop waitfor, TimingPauser timeoutPauser) {
        long waitStartTimeMs = System.currentTimeMillis();
        while (isStarted() && !isClosing() && !waitfor.isAlive()) {
            try {
                timeoutPauser.pause(WAIT_TO_START_MS, TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                // The child can start or the group can stop during the last pause.
                if (waitfor.isAlive() || !isStarted() || isClosing())
                    return;
                long waitTime = System.currentTimeMillis() - waitStartTimeMs;
                String coreState = core == null
                        ? "Core loop not configured"
                        : EventLoopStateRenderer.INSTANCE.render("Core", core);
                String monitorState = EventLoopStateRenderer.INSTANCE.render("Monitor", monitor);
                String threadDump = renderThreadDump();
                Jvm.error().on(EventGroup.class, format("Timed out waiting for start! (waited %,dms)%n" +
                                "%s%n%n" +
                                "%s%n%n" +
                                "%s%n",
                        waitTime,
                        coreState,
                        monitorState,
                        threadDump));
                String message = format("Timed out waiting %,dms for %s to start%n%s%n%n%s%n%n%s",
                        waitTime,
                        waitfor.name(),
                        coreState,
                        monitorState,
                        threadDump);
                TimeoutException te = new TimeoutException(message);
                te.initCause(e);
                throw Jvm.rethrow(te);
            }
        }
    }

    private static String renderThreadDump() {
        final Map<Thread, StackTraceElement[]> allStackTraces = Thread.getAllStackTraces();
        StringBuilder stringBuilder = new StringBuilder();
        stringBuilder.append("Thread dump at time of occurrence:\n\n");
        allStackTraces.forEach((key, value) -> {
            stringBuilder.append("------- Thread '").append(key.getName()).append("'\n");
            Threads.renderStackTrace(stringBuilder, value);
            stringBuilder.append("\n\n");
        });
        return stringBuilder.toString();
    }

    @Override
    protected void performStopFromNew() {
        performStop();
    }

    @Override
    protected void performStopFromStarted() {
        performStop();
    }

    private void performStop() {
        replicationInbox.seal();
        concurrentInboxes.forEach(HandlerInbox::seal);
        List<AbstractLifecycleEventLoop> children = new ArrayList<>(concThreads);
        children.add(replication);
        children.add(blocking);
        children.add(core);
        monitor.stop();
        // Never ask the common pool to join the callback performing this stop.
        Thread caller = Thread.currentThread();
        AbstractLifecycleEventLoop current = null;
        for (AbstractLifecycleEventLoop loop : children) {
            if (loop != null && loop.isRunningOnThread(caller)) {
                current = loop;
                break;
            }
        }
        if (current != null)
            children.remove(current);
        try {
            EventLoops.stopAll(children);
        } finally {
            if (current != null)
                current.stop();
        }
    }

    /**
     * Returns {@code true} if the core loop thread is running. If no core loop
     * is configured the state of the monitor loop is reported instead.
     */
    @Override
    public boolean isAlive() {
        return (core == null ? monitor : core).isAlive();
    }

    @Override
    protected void performClose() {
        super.performClose();
        closeQuietly(
                core,
                monitor,
                replication,
                blocking
        );

        closeQuietly(concThreads);
        if (replication == null)
            replicationInbox.closePending();
        for (int i = 0; i < concThreads.size(); i++)
            if (concThreads.get(i) == null)
                concurrentInboxes.get(i).closePending();
    }

    @Override
    public boolean runsInsideCoreLoop() {
        return core != null && core.runsInsideCoreLoop();
    }

    @Override
    public boolean isRunningOnThread(Thread thread) {
        if (core != null && core.isRunningOnThread(thread) ||
                blocking != null && blocking.isRunningOnThread(thread) ||
                monitor.isRunningOnThread(thread) ||
                replication != null && replication.isRunningOnThread(thread))
            return true;
        for (VanillaEventLoop child : concThreads)
            if (child != null && child.isRunningOnThread(thread))
                return true;
        return false;
    }

    @Override
    public void privateGroup(boolean privateGroup) {
        super.privateGroup(privateGroup);
        if (core != null) {
            core.privateGroup(privateGroup);
        }
    }
}
