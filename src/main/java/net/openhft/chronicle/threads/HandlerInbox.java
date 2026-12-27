/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.threads;

import net.openhft.chronicle.core.Jvm;
import net.openhft.chronicle.core.io.Closeable;
import net.openhft.chronicle.core.threads.EventHandler;

import java.util.Objects;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Producers publish with one CAS. A null handler marks a permanently sealed
 * inbox. Only the consumer traverses a batch, after detaching it from producers.
 */
final class HandlerInbox {
    private final AtomicReference<Entry> head = new AtomicReference<>();
    private final AtomicInteger changes = new AtomicInteger();
    private final AtomicInteger users = new AtomicInteger();
    private Runnable cleanup;
    private final AtomicReference<Thread> drainer = new AtomicReference<>();

    private static final class Entry {
        final EventHandler handler;
        Entry next;

        Entry(EventHandler handler) {
            this.handler = handler;
        }
    }

    // The first offer to an uninitialised child also claims its construction.
    boolean offer(AbstractLifecycleEventLoop owner, EventHandler handler) {
        Entry entry = new Entry(Objects.requireNonNull(handler));
        Entry previous;
        do {
            previous = head.get();
            entry.next = previous;
            owner.rejectIfStopped();
            if (sealed(entry.next))
                throw new RejectedExecutionException(owner.name() + ": handler admission is closed");
        } while (!head.compareAndSet(previous, entry));
        return previous == null;
    }

    private static boolean sealed(Entry entry) {
        return entry != null && entry.handler == null;
    }

    void seal() {
        Entry marker = new Entry(null);
        do {
            marker.next = head.get();
            if (sealed(marker.next))
                return;
        } while (!head.compareAndSet(marker.next, marker));
    }

    boolean isSealed() {
        return sealed(head.get());
    }

    boolean hasWork() {
        Entry first = head.get();
        return first != null && first.handler != null;
    }

    void drain(Consumer<EventHandler> consumer) {
        Entry batch;
        do {
            batch = head.get();
            if (batch == null || sealed(batch))
                return;
        } while (!head.compareAndSet(batch, null));

        deliver(batch, consumer);
    }

    private void deliver(Entry batch, Consumer<EventHandler> consumer) {
        Entry fifo = null;
        while (batch != null) {
            Entry next = batch.next;
            batch.next = fifo;
            fifo = batch;
            batch = next;
        }
        Throwable primary = null;
        for (Entry e = fifo; e != null; e = e.next) {
            try {
                consumer.accept(e.handler);
            } catch (RuntimeException | AssertionError failure) {
                Closeable.closeQuietly(e.handler);
                Jvm.warn().on(getClass(), "Could not install accepted handler", failure);
            } catch (Throwable failure) {
                Closeable.closeQuietly(e.handler);
                if (primary == null)
                    primary = failure;
                else
                    primary.addSuppressed(failure);
            }
        }
        if (primary != null)
            throw Jvm.rethrow(primary);
    }

    // An overlapping or re-entrant caller leaves work for the current drainer.
    // Nobody waits for a callback to return.
    void signal(Runnable update) {
        if (changes.getAndIncrement() != 0 || !enter())
            return;
        Throwable primary = null;
        boolean failed = true;
        int seen = 1;
        try {
            do {
                drainer.set(Thread.currentThread());
                try {
                    update.run();
                } catch (Throwable t) {
                    if (primary == null)
                        primary = t;
                    else
                        primary.addSuppressed(t);
                } finally {
                    drainer.set(null);
                }
                seen = changes.addAndGet(-seen);
            } while (seen != 0);
            failed = false;
        } finally {
            if (failed)
                changes.addAndGet(-seen);
            exit();
        }
        if (primary != null)
            throw Jvm.rethrow(primary);
    }

    boolean isDrainer() {
        return drainer.get() == Thread.currentThread();
    }

    // Count callback owners, never individual actions. The sign bit prevents
    // entry after close, even if a worker was submitted but has not run yet.
    boolean enter() {
        int count;
        do {
            count = users.get();
            if (count < 0)
                return false;
        } while (!users.compareAndSet(count, count + 1));
        return true;
    }

    void exit() {
        if (users.decrementAndGet() == Integer.MIN_VALUE)
            cleanup.run();
    }

    void closeWhenIdle(Runnable action) {
        seal();
        cleanup = action;
        if (users.getAndAdd(Integer.MIN_VALUE) == 0)
            action.run();
    }

    void drainSealed(Consumer<EventHandler> consumer) {
        seal();
        Entry marker = head.getAndSet(new Entry(null));
        deliver(marker.next, consumer);
    }

    void closePending() {
        drainSealed(Closeable::closeQuietly);
    }
}
