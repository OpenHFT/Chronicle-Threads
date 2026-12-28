/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.threads;

import net.openhft.chronicle.core.Jvm;
import net.openhft.chronicle.core.StackTrace;
import net.openhft.chronicle.core.threads.CleaningThread;
import net.openhft.chronicle.core.threads.ThreadDump;
import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Creates named threads within a dedicated group.  The first thread is named
 * {@code groupName} and each subsequent one is suffixed with {@code -n} where
 * {@code n} increments from one.  Every thread is a {@link CleaningThread} so
 * that thread-local resources are cleared when it terminates.
 */
public class NamedThreadFactory extends ThreadGroup implements ThreadFactory {
    private final AtomicInteger id = new AtomicInteger();
    private final String nameShadow;
    private final Boolean daemonShadow;
    private final Integer priority;
    private final StackTrace createdHere;
    private final boolean inEventLoop;
    private final Set<Thread> createdThreads = Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
    private long createdCount; // guarded by createdThreads

    public NamedThreadFactory(String name) {
        this(name, null, null);
    }

    public NamedThreadFactory(String name, Boolean daemon) {
        this(name, daemon, null);
    }

    public NamedThreadFactory(String name, Boolean daemon, Integer priority) {
        this(name, daemon, priority, false);
    }

    /**
     * Constructs a factory with the supplied options.
     *
     * @param name        prefix used for the thread group and thread names
     * @param daemon      set to {@code true} if created threads should be daemons
     * @param priority    priority to assign or {@code null} for the JVM default
     * @param inEventLoop mark threads as part of an event loop for monitoring
     */
    public NamedThreadFactory(String name, Boolean daemon, Integer priority, boolean inEventLoop) {
        super(nameAfterCheckingPriority(name, priority));
        this.nameShadow = name;
        this.daemonShadow = daemon;
        this.priority = priority;
        this.inEventLoop = inEventLoop;
        createdHere = Jvm.isResourceTracing() ? new StackTrace("NamedThreadFactory created here") : null;
    }

    // Validate before the ThreadGroup constructor registers the new group with its parent.
    private static String nameAfterCheckingPriority(String name, Integer priority) {
        if (priority != null && (priority < Thread.MIN_PRIORITY || priority > Thread.MAX_PRIORITY))
            throw new IllegalArgumentException("Thread priority must be in 1..10: " + priority);
        return name;
    }

    /**
     * Returns a new {@link CleaningThread} executing the given task.  The
     * thread name is formed by {@link Threads#threadGroupPrefix()} followed by
     * the factory name.  Subsequent threads append {@code -n} where {@code n}
     * is an incrementing number.
     */
    @Override
    @NotNull
    public Thread newThread(@NotNull Runnable r) {
        final int idSnapshot = this.id.getAndIncrement();
        final String nameN = Threads.threadGroupPrefix() + (idSnapshot == 0 ? this.nameShadow : (this.nameShadow + '-' + idSnapshot));
        Thread t = new CleaningThread(r, nameN, inEventLoop);
        ThreadDump.add(t, createdHere);
        if (daemonShadow != null)
            t.setDaemon(daemonShadow);
        if (priority != null)
            t.setPriority(priority);
        synchronized (createdThreads) {
            createdThreads.add(t);
            createdCount++;
        }
        return t;
    }

    /**
     * Visits every live (non-{@link Thread.State#TERMINATED}) thread created by this factory
     * without requiring reflective access to {@code java.util.concurrent} internals.
     *
     * @param consumer action to invoke for each live thread
     */
    void forEachLiveThread(@NotNull Consumer<Thread> consumer) {
        List<Thread> snapshot = new ArrayList<>();
        addLiveThreadsTo(snapshot);
        for (Thread t : snapshot) {
            if (t.getState() != Thread.State.TERMINATED)
                consumer.accept(t);
        }
    }

    /**
     * Adds every live thread created by this factory to the list.
     *
     * @return the {@link #createdCount()} that the threads were taken at
     */
    long addLiveThreadsTo(@NotNull List<Thread> threads) {
        synchronized (createdThreads) {
            for (Thread t : createdThreads) {
                if (t != null && t.getState() != Thread.State.TERMINATED)
                    threads.add(t);
            }
            return createdCount;
        }
    }

    /**
     * @return how many threads this factory has created, including those that have ended
     */
    long createdCount() {
        synchronized (createdThreads) {
            return createdCount;
        }
    }

    /**
     * Interrupts every thread currently in this group.  Threads that have
     * already finished are ignored.
     */
    public void interruptAll() {
        Thread[] list = new Thread[activeCount() + 1];
        super.enumerate(list);
        for (Thread thread : list) {
            if (thread != null)
                thread.interrupt();
        }
    }
}
