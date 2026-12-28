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
 * The first poll invokes {@link #timedAction()}. A positive delay rearms the
 * timer. Zero and negative delays leave it ready for the next poll, but only
 * a negative delay reports work. {@link VanillaEventLoop} polls timers at its
 * own cadence. Throw {@link InvalidEventHandlerException} to deregister.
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
    private enum State { READY, WAITING }

    private State state = State.READY;
    private long nextRunNS;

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
        if (state == State.WAITING && now - nextRunNS < 0)
            return false;
        return rearm(now, timedAction());
    }

    private boolean rearm(long startNS, long delayUS) {
        if (delayUS <= 0) {
            state = State.READY;
            return delayUS < 0;
        }
        nextRunNS = startNS + TimeUnit.MICROSECONDS.toNanos(delayUS);
        state = State.WAITING;
        return false;
    }

    long nanoTime() {
        return System.nanoTime();
    }

    /**
     * Performs the timed work and specifies the delay until the next call.
     *
     * @return delay in microseconds from the start of this poll, or a negative
     *         value to report work and remain eligible on the next poll
     */
    protected abstract long timedAction() throws InvalidEventHandlerException;

    @NotNull
    @Override
    public HandlerPriority priority() {
        return HandlerPriority.TIMER;
    }
}
