/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.threads;

import net.openhft.chronicle.core.Jvm;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;

import static net.openhft.chronicle.threads.LongPauser.ToStringHelper.*;

/**
 * A {@link Pauser} that steps from busy spinning to yielding and finally to
 * sleeping. Each phase increases in duration so that the thread backs off from
 * active waiting in a controlled manner. The pauser busy spins until
 * {@code minBusy} has elapsed since the first pause, then yields until
 * {@code minYield} has elapsed since the first pause and finally sleeps,
 * starting at {@code minTime} and growing to {@code maxTime}. Both thresholds
 * are times, not counts, so the yield phase lasts {@code minYield - minBusy},
 * and there is none if {@code minYield <= minBusy}. {@link #reset()} starts
 * the sequence again.
 */
public class LongPauser implements Pauser, TimingPauser {
    private static final String SHOW_PAUSES = Jvm.getProperty("pauses.show");
    private final long minPauseTimeNS;
    private final long maxPauseTimeNS;
    private final AtomicBoolean pausing = new AtomicBoolean();
    private final long minBusyNS;
    private final long minYieldNS;
    private long firstPauseNS = Long.MAX_VALUE;
    private long pauseTimeNS;
    private long timePaused = 0;
    private long countPaused = 0;
    @Nullable
    private transient volatile Thread thread = null;
    private long yieldStart = 0;
    private long pauseUntilNS = 0;
    private boolean asyncPausing = false;

    /**
     * Creates a pauser that progressively backs off from busy work to sleep.
     *
     * @param minBusy  time since the first pause during which the pauser busy spins
     * @param minYield time since the first pause, including the busy period,
     *                 before sleeping starts; has no effect if {@code <= minBusy}
     * @param minTime  starting sleep period once yielding ends
     * @param maxTime  upper bound for the sleep period
     * @param timeUnit unit for all the time values
     */
    public LongPauser(int minBusy, int minYield, long minTime, long maxTime, @NotNull TimeUnit timeUnit) {
        this.minBusyNS = timeUnit.toNanos(minBusy);
        this.minYieldNS = timeUnit.toNanos(minYield);
        this.minPauseTimeNS = timeUnit.toNanos(minTime);
        this.maxPauseTimeNS = timeUnit.toNanos(maxTime);
        pauseTimeNS = minPauseTimeNS;
    }

    /**
     * Clears the pause state so the next call starts at the busy-spin phase.
     */
    @Override
    public void reset() {
        if (yieldStart > 0) {
            recordYieldTime();
            countPaused++;
        }
        pauseTimeNS = minPauseTimeNS;
        pauseUntilNS = 0;
        asyncPausing = false;
        if (SHOW_PAUSES != null && firstPauseNS < Long.MAX_VALUE)
            showPauses();
        firstPauseNS = Long.MAX_VALUE;
    }

    /**
     * Pause using the next step in the busy-spin/yield/sleep sequence.
     * This is a convenience for {@link #pause(long, TimeUnit)} with an
     * effectively infinite timeout.
     */
    @Override
    public void pause() {
        try {
            pause(Long.MAX_VALUE, TimeUnit.SECONDS);
        } catch (TimeoutException ignored) {
            // ignore - effectively infinite timeout should not expire
        }
    }

    /**
     * Begin a pause without blocking. The pause length follows the
     * current phase of the strategy and {@link #asyncPausing()} can be used to
     * query completion.
     */
    @Override
    public void asyncPause() {
        if (pauseTimeNS > 0) {
            pauseUntilNS = nanoTime() + pauseTimeNS;
            asyncPausing = true;
        } else {
            pauseUntilNS = 0;
            asyncPausing = false;
        }
        increasePauseTimeNS();
    }

    /**
     * Determine whether the pause started by {@link #asyncPause()} has finished.
     *
     * @return {@code true} while the thread should remain paused
     */
    @Override
    public boolean asyncPausing() {
        if (!asyncPausing)
            return false;
        if (pauseUntilNS - nanoTime() > 0)
            return true;
        asyncPausing = false;
        return false;
    }

    // Control async deadlines independently of scheduler delays in LongPauserTest and LongAsyncIntervalTest.
    long nanoTime() {
        return System.nanoTime();
    }

    private void showPauses() {
        String name = Thread.currentThread().getName();
        if (name.startsWith(SHOW_PAUSES))
            Jvm.perf().on(getClass(), " paused for " + (System.nanoTime() - firstPauseNS) / 1e6 + " ms.");
    }

    /**
     * Implementation of the pause method for the LongPauser. This method introduces pauses of
     * increasing duration up to a specified timeout. If the timeout is exceeded, a TimeoutException is thrown.
     *
     * @param timeout  The maximum time duration to wait before throwing a TimeoutException.
     * @param timeUnit The unit of the timeout parameter.
     * @throws TimeoutException If the pause exceeds the specified timeout.
     */
    @Override
    public void pause(long timeout, @NotNull TimeUnit timeUnit) throws TimeoutException {
        // Increment the pause count
        countPaused++;

        // Get the current time in nanoseconds
        final long now = System.nanoTime();

        // Check if this is the first pause; if so, record the time of the first pause
        if (firstPauseNS == Long.MAX_VALUE)
            firstPauseNS = now;

        // If the current time is within the minimum busy period, do a nanosecond pause and return
        if (now < firstPauseNS + minBusyNS) {
            Jvm.nanoPause();
            return;
        }

        // If the current time is within the minimum yield period, yield the thread and return
        if (now < firstPauseNS + minYieldNS) {
            this.yield();
            return;
        }

        // If a finite timeout is given, check if it's exceeded and throw a TimeoutException if it is
        if (timeout < Long.MAX_VALUE && (firstPauseNS + timeUnit.toNanos(timeout) - now < 0)) {
            throw new TimeoutException();
        }

        // Record time spent in yield phase (including any actions between pauses)
        recordYieldTime();

        // Pause for the current pause duration
        doPause(pauseTimeNS);

        // Increase the pause duration for the next pause
        increasePauseTimeNS();
    }

    private void increasePauseTimeNS() {
        long step = (pauseTimeNS >> 6) + 10_000;
        long next = step > 0 && pauseTimeNS > Long.MAX_VALUE - step
                ? Long.MAX_VALUE : pauseTimeNS + step;
        pauseTimeNS = Math.min(maxPauseTimeNS, next);
    }

    private void recordYieldTime() {
        if (yieldStart > 0) {
            long time = System.nanoTime() - yieldStart;
            timePaused += time;
            yieldStart = 0;
        }
    }

    private void yield() {
        if (yieldStart == 0)
            yieldStart = System.nanoTime();
        Thread.yield();
    }

    /**
     * Sleep for the supplied time while recording pause statistics.
     *
     * @param delayNs pause duration in nanoseconds
     */
    void doPause(long delayNs) {
        long start = System.nanoTime();
        thread = Thread.currentThread();
        pausing.set(true);
        if (!thread.isInterrupted())
            LockSupport.parkNanos(delayNs);
        pausing.set(false);
        thread = null;
        long time = System.nanoTime() - start;
        timePaused += time;
    }

    @Override
    public void unpause() {
        final Thread threadSnapshot = this.thread;
        if (threadSnapshot != null && pausing.get())
            LockSupport.unpark(threadSnapshot);
    }

    /**
     * Returns the total time that the thread has been paused, in milliseconds.
     *
     * @return total paused time in milliseconds.
     */
    @Override
    public long timePaused() {
        return timePaused / 1_000_000;
    }

    /**
     * Returns the total number of pauses that have been initiated.
     *
     * @return the total count of pauses.
     */
    @Override
    public long countPaused() {
        return countPaused;
    }

    /**
     * Provides a human-readable description of the pauser's configuration.
     *
     * @return a string representing the configured pause strategy.
     */
    @Override
    public String toString() {
        if (minBusyNS == balancedSample.minBusyNS
                && minYieldNS == balancedSample.minYieldNS
                && minPauseTimeNS == balancedSample.minPauseTimeNS) {
            if (maxPauseTimeNS == balancedSample.maxPauseTimeNS) {
                return "PauserMode.balanced";
            } else {
                return "Pauser.balancedUpToMillis(" + maxPauseTimeNS / 1_000_000 + ")";
            }
        }
        if (minBusyNS == millisSample.minBusyNS
                && minYieldNS == millisSample.minYieldNS
                && minPauseTimeNS >= millisSample.minPauseTimeNS
                && maxPauseTimeNS >= millisSample.maxPauseTimeNS)
            return "Pauser.milli(" + minPauseTimeNS / 1_000_000 + ", " + maxPauseTimeNS / 1_000_000 + ")";

        if (minBusyNS == sleepySample.minBusyNS
                && minYieldNS == sleepySample.minYieldNS
                && minPauseTimeNS == sleepySample.minPauseTimeNS
                && maxPauseTimeNS == sleepySample.maxPauseTimeNS)
            return "PauserMode.sleepy";

        return "LongPauser{" +
                "minBusyNS=" + minBusyNS +
                ", minYieldNS=" + minYieldNS +
                ", minPauseTimeNS=" + minPauseTimeNS +
                ", maxPauseTimeNS=" + maxPauseTimeNS +
                '}';
    }

    static class ToStringHelper {
        static final LongPauser sleepySample = (LongPauser) Pauser.sleepy();
        static final LongPauser balancedSample = (LongPauser) Pauser.balanced();
        static final LongPauser millisSample = (LongPauser) Pauser.millis(1, 1);
    }
}
