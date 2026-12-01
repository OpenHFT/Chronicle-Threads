/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.threads;

import net.openhft.chronicle.core.threads.EventHandler;
import net.openhft.chronicle.core.threads.HandlerPriority;
import net.openhft.chronicle.core.threads.InvalidEventHandlerException;
import org.jetbrains.annotations.NotNull;

import java.util.concurrent.TimeUnit;

/**
 * Base {@link EventHandler} that schedules itself using
 * the return value of {@link #timedAction()}.
 * <p>
 * The first invocation calls {@link #timedAction()} immediately. Its return
 * value determines the delay until the next callback. A negative delay signals
 * that the handler did work and asks the loop to poll again.
 *
 * <pre>
 * class HeartbeatHandler extends TimedEventHandler {
 *     &#64;Override
 *     protected long timedAction() {
 *         sendHeartbeat();
 *         return 500_000; // run again in half a second
 *     }
 * }
 * </pre>
 */
public abstract class TimedEventHandler implements EventHandler {
    /** next scheduled run time in {@link System#nanoTime()} units. */
    private long nextRunNS;
    private boolean scheduled;

    /**
     * Executes the handler when the scheduled time has arrived.
     * <p>
     * The first call invokes {@link #timedAction()} even if the monotonic clock
     * has a negative origin. Later calls check elapsed time against the deadline.
     * The deadline uses the clock sampled before the callback, so the time spent
     * in the callback counts towards its delay. A delay larger than the maximum
     * representable nanosecond interval saturates at {@link Long#MAX_VALUE}.
     *
     * @return true when the callback returns a negative delay, otherwise false
     */
    @Override
    public boolean action() throws InvalidEventHandlerException {
        long now = nanoTime();
        if (!scheduled || now - nextRunNS >= 0) {
            long delayUS = timedAction();
            if (delayUS < 0)
                return true;
            scheduled = true;
            nextRunNS = now + TimeUnit.MICROSECONDS.toNanos(delayUS);
        }
        return false;
    }

    long nanoTime() {
        return System.nanoTime();
    }

    /**
     * Performs the timed work and specifies the delay until the next call.
     *
     * @return delay in microseconds. A negative value requests immediate polling.
     *         A delay too large to convert saturates at {@link Long#MAX_VALUE} nanoseconds.
     */
    protected abstract long timedAction() throws InvalidEventHandlerException;

    @NotNull
    @Override
    public HandlerPriority priority() {
        return HandlerPriority.TIMER;
    }
}
