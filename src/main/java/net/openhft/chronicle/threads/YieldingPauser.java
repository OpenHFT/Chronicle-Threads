/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.threads;

import net.openhft.chronicle.core.Jvm;
import org.jetbrains.annotations.NotNull;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Pauser that spins for a fixed number of calls and then yields.
 *
 * <p>It consumes less CPU than {@link BusyPauser} yet avoids the sleeping
 * stage used by {@link LongPauser}. Use it when short bursts of activity are
 * expected but the thread must remain responsive.</p>
 */
public class YieldingPauser implements TimingPauser {
    // TODO CORE-116: In 2027.x, yield by default when the configured maximum pause is zero.
    static final boolean YIELD_AT_ZERO = Jvm.getBoolean("chronicle.threads.yieldAtZero");
    static final int DEFAULT_MIN_BUSY = 2;

    static TimingPauser forAvailableProcessors(int minBusy) {
        SleepyWarning.warnSleepy();
        if (Pauser.SLEEPY)
            return Pauser.sleepy();
        return Pauser.BALANCED ? Pauser.balanced() : new YieldingPauser(minBusy);
    }

    final int minBusy;
    int count = 0;
    private long timePaused = 0;
    private long countPaused = 0;
    private long yieldStart = 0;
    private long timeOutStart = Long.MAX_VALUE;

    /**
     * @param minBusy the {@link #pause()} call number at which yielding
     *                starts; the first {@code minBusy - 1} calls spin, and
     *                {@code 0} or {@code 1} yields on the first call.
     */
    public YieldingPauser(int minBusy) {
        this.minBusy = minBusy;
    }

    @Override
    public void reset() {
        recordYieldTime();
        count = 0;
        timeOutStart = Long.MAX_VALUE;
    }

    /**
     * Increments an internal counter and either spins or yields.
     *
     * <p>While the count is below {@code minBusy} a safepoint is executed and
     * the method returns. Once the threshold is passed the thread yields and the
     * time spent yielding is measured.</p>
     */
    @Override
    public void pause() {
        if (count < minBusy && ++count < minBusy) {
            ++countPaused;
            Jvm.safepoint();
            return;
        }
        yield0();
        recordYieldTime();
    }

    /**
     * Variant of {@link #pause()} that fails after the given timeout.
     *
     * <p>The first call records the start time. Once yielding begins the elapsed
     * time is checked and a {@link TimeoutException} is thrown when the limit is
     * exceeded.</p>
     *
     * @param timeout  maximum time to wait
     * @param timeUnit unit of the timeout
     * @throws TimeoutException if the elapsed time passes the timeout
     */
    @Override
    public void pause(long timeout, @NotNull TimeUnit timeUnit) throws TimeoutException {
        if (timeOutStart == Long.MAX_VALUE)
            timeOutStart = nanoTime();

        if (count < minBusy && ++count < minBusy)
            return;
        yield0();

        if (nanoTime() - timeOutStart > timeUnit.toNanos(timeout))
            throw new TimeoutException();
        recordYieldTime();
    }

    // A package-local clock seam lets deadline tests distinguish pauser behaviour from
    // OS descheduling. The production clock and strict timeout boundary are unchanged.
    long nanoTime() {
        return System.nanoTime();
    }

    /**
     * Records and accumulates the duration of yielding if any, and resets the start time of yielding.
     */
    void recordYieldTime() {
        if (yieldStart > 0) {
            long time = System.nanoTime() - yieldStart;
            timePaused += time;
            countPaused++;
            yieldStart = 0;
        }
    }

    /**
     * Initiates or continues a yielding phase for this pauser.
     */
    void yield0() {
        if (yieldStart == 0)
            yieldStart = System.nanoTime();
        Thread.yield();
    }

    @Override
    public void unpause() {
        // Do nothing
    }

    /**
     * Returns the total time this pauser has spent yielding, measured in milliseconds.
     *
     * @return total yielding time in milliseconds
     */
    @Override
    public long timePaused() {
        return timePaused / 1_000_000;
    }

    /**
     * Returns the number of times this pauser has been activated, including both busy-wait and yield iterations.
     *
     * @return the total number of pause activations
     */
    @Override
    public long countPaused() {
        return countPaused;
    }

    /**
     * Provides a string representation of this pauser, which varies based on the {@code minBusy} configuration.
     *
     * @return a string representation identifying the mode and settings of this pauser
     */
    @Override
    public String toString() {
        if (minBusy == DEFAULT_MIN_BUSY)
            return "PauserMode.yielding";
        return "YieldingPauser{" +
                "minBusy=" + minBusy +
                '}';
    }
}
