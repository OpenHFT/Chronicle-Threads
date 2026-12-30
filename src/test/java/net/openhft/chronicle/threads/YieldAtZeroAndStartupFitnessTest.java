/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.threads;

import net.openhft.affinity.Affinity;
import net.openhft.chronicle.core.threads.EventHandler;
import net.openhft.chronicle.core.threads.HandlerPriority;
import net.openhft.chronicle.core.util.Histogram;
import org.junit.jupiter.api.Test;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

@SuppressWarnings("deprecation")
class YieldAtZeroAndStartupFitnessTest {
    private static final long READINESS_TIMEOUT_MS = 5_000L;

    private static void awaitBounded(BooleanSupplier condition,
                                     AtomicReference<Throwable> workerFailure,
                                     long timeoutMs,
                                     String description) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (!condition.getAsBoolean()) {
            Throwable err = workerFailure.get();
            if (err != null) {
                throw new IllegalStateException(description + " failed during worker setup", err);
            }
            if (System.nanoTime() >= deadline) {
                throw new TimeoutException(description + " timed out after " + timeoutMs + " ms");
            }
            Thread.sleep(1);
        }
        Throwable err = workerFailure.get();
        if (err != null) {
            throw new IllegalStateException(description + " failed during worker setup", err);
        }
    }

    private static void runCell(String label, boolean yieldingPauser, long timerIntervalMs,
                                int contenders, boolean yieldingContenders, int pinCpu, int repeats) throws Exception {
        BitSet single = new BitSet();
        single.set(pinCpu);
        runCellWithHooks(label, yieldingPauser, timerIntervalMs, contenders, yieldingContenders,
                pinCpu, repeats, () -> Affinity.setAffinity(single), () -> Affinity.setAffinity(single));
    }

    static void runCellWithHooks(String label, boolean yieldingPauser, long timerIntervalMs,
                                 int contenders, boolean yieldingContenders, int pinCpu, int repeats,
                                 Runnable contenderSetup, Runnable loopSetup) throws Exception {
        BitSet saved = Affinity.getAffinity();
        ThreadMXBean tmx = ManagementFactory.getThreadMXBean();
        tmx.setThreadCpuTimeEnabled(true);

        double sumLoopCpuPct = 0;
        double sumContenderCpuPct = 0;
        long sumPolls = 0;
        long sumUsefulWork = 0;
        long sumTimers = 0;
        Histogram fullWindowJitter = new Histogram(32, 7);
        int observedCpu = -1;

        for (int r = 0; r < repeats; r++) {
            AtomicBoolean stopContenders = new AtomicBoolean(false);
            AtomicReference<Throwable> workerFailure = new AtomicReference<>();
            List<Thread> hogs = new ArrayList<>();
            long[] hogTids = new long[contenders];
            AtomicInteger hogReady = new AtomicInteger();

            Pauser pauser = yieldingPauser
                    ? YieldingPauser.forAvailableProcessors(2)
                    : new LongPauser(Pauser.MIN_BUSY, 800, 200, 0, TimeUnit.MICROSECONDS);

            AtomicLong loopPolls = new AtomicLong();
            AtomicLong usefulWork = new AtomicLong();
            AtomicLong timerCalls = new AtomicLong();
            AtomicLong lastTimerNs = new AtomicLong();
            AtomicLong loopTid = new AtomicLong();
            AtomicInteger boundCpu = new AtomicInteger(-1);
            AtomicBoolean measuring = new AtomicBoolean(false);

            VanillaEventLoop loop = new VanillaEventLoop(null, "fact-" + label + "-" + r, pauser,
                    timerIntervalMs, true, "none",
                    EnumSet.of(HandlerPriority.REPLICATION, HandlerPriority.REPLICATION_TIMER));

            loop.addHandler(new EventHandler() {
                @Override public HandlerPriority priority() { return HandlerPriority.REPLICATION; }
                @Override public boolean action() {
                    if (loopTid.get() == 0 && workerFailure.get() == null) {
                        try {
                            loopSetup.run();
                            if (pinCpu >= 0)
                                boundCpu.set(Affinity.getCpu());
                            loopTid.set(Thread.currentThread().getId());
                        } catch (Throwable t) {
                            workerFailure.compareAndSet(null, t);
                            return false;
                        }
                    }
                    long p = loopPolls.incrementAndGet();
                    if ((p & 63) == 0) {
                        if (measuring.get()) usefulWork.incrementAndGet();
                        return true;
                    }
                    return false;
                }
            });
            loop.addHandler(new EventHandler() {
                @Override public HandlerPriority priority() { return HandlerPriority.REPLICATION_TIMER; }
                @Override public boolean action() {
                    if (measuring.get()) {
                        long now = System.nanoTime();
                        long prev = lastTimerNs.getAndSet(now);
                        if (prev != 0) fullWindowJitter.sample(now - prev);
                        timerCalls.incrementAndGet();
                    }
                    return false;
                }
            });

            try {
                for (int i = 0; i < contenders; i++) {
                    final int idx = i;
                    Thread hog = new Thread(() -> {
                        try {
                            contenderSetup.run();
                            hogTids[idx] = Thread.currentThread().getId();
                            hogReady.incrementAndGet();
                        } catch (Throwable t) {
                            workerFailure.compareAndSet(null, t);
                            return;
                        }
                        long x = 1;
                        while (!stopContenders.get() && !Thread.currentThread().isInterrupted()) {
                            for (int k = 0; k < 500; k++)
                                x = x * 6364136223846793005L + 1;
                            if (yieldingContenders)
                                Thread.yield();
                        }
                        if (x == 0) System.out.print("");
                    }, "cpu-contender-" + i);
                    hog.setDaemon(true);
                    hog.start();
                    hogs.add(hog);
                }
                awaitBounded(() -> hogReady.get() >= contenders, workerFailure,
                        READINESS_TIMEOUT_MS, "contender readiness (" + label + ")");

                loop.start();
                awaitBounded(() -> loopTid.get() != 0, workerFailure,
                        READINESS_TIMEOUT_MS, "event loop readiness (" + label + ")");

                Thread.sleep(30); // warmup
                loopPolls.set(0);
                usefulWork.set(0);
                timerCalls.set(0);
                lastTimerNs.set(0);
                long tid = loopTid.get();
                long[] hogCpuBefore = new long[contenders];
                for (int i = 0; i < contenders; i++) hogCpuBefore[i] = tmx.getThreadCpuTime(hogTids[i]);
                long cpuBefore = tmx.getThreadCpuTime(tid);
                long wallBefore = System.nanoTime();
                measuring.set(true);
                Thread.sleep(150);
                measuring.set(false);
                long wallNs = System.nanoTime() - wallBefore;
                long cpuNs = tmx.getThreadCpuTime(tid) - cpuBefore;
                long hogCpuNs = 0;
                for (int i = 0; i < contenders; i++) hogCpuNs += (tmx.getThreadCpuTime(hogTids[i]) - hogCpuBefore[i]);

                sumLoopCpuPct += (100.0 * cpuNs / wallNs);
                sumContenderCpuPct += (100.0 * hogCpuNs / wallNs);
                sumPolls += loopPolls.get();
                sumUsefulWork += usefulWork.get();
                sumTimers += timerCalls.get();
                observedCpu = boundCpu.get();
            } finally {
                stopContenders.set(true);
                loop.close();
                for (Thread h : hogs) {
                    h.interrupt();
                    h.join(2_000L);
                    assertFalse(h.isAlive(), "Contender thread leaked alive: " + h.getName());
                }
                assertTrue(loop.isStopped(), "VanillaEventLoop must be stopped in finally");
                if (!saved.isEmpty())
                    Affinity.setAffinity(saved);
            }
        }
        System.out.printf("FACT2x2 [%-22s] pauser=%-14s timer=%dms cpu=%d runs=%d: loopCpu=%5.1f%% hogsCpu=%5.1f%% avgPolls=%,9d avgWork=%,7d avgTimers=%,9d fullSamples=%,9d p50=%,9.0fns p99=%,9.0fns max=%,9.0fns%n",
                label, yieldingPauser ? "Yielding(2)" : "Long(0)", timerIntervalMs, observedCpu, repeats,
                sumLoopCpuPct / repeats, sumContenderCpuPct / repeats,
                sumPolls / repeats, sumUsefulWork / repeats, sumTimers / repeats,
                fullWindowJitter.totalCount(),
                fullWindowJitter.totalCount() > 0 ? fullWindowJitter.percentile(0.50) : -1,
                fullWindowJitter.totalCount() > 0 ? fullWindowJitter.percentile(0.99) : -1,
                fullWindowJitter.totalCount() > 0 ? fullWindowJitter.max() : -1);
    }

    @Test
    void factorial2x2PauserAndTimerComparisonAcrossDedicatedAndOversubscribedCpus() throws Exception {
        BitSet allowed = Affinity.getAffinity();
        int pinCpu = allowed.nextSetBit(0);
        assumeTrue(pinCpu >= 0, "The CPU comparison requires an available affinity mask");
        for (boolean yieldingPauser : new boolean[]{false, true}) {
            for (long timerMs : new long[]{0L, 1L}) {
                runCell("dedicated-0-hogs", yieldingPauser, timerMs, 0, false, pinCpu, 3);
            }
        }
        for (boolean yieldingPauser : new boolean[]{false, true}) {
            for (long timerMs : new long[]{0L, 1L}) {
                runCell("4x-busy-hogs", yieldingPauser, timerMs, 4, false, pinCpu, 3);
            }
        }
        for (boolean yieldingPauser : new boolean[]{false, true}) {
            for (long timerMs : new long[]{0L, 1L}) {
                runCell("4x-yielding-hogs", yieldingPauser, timerMs, 4, true, pinCpu, 3);
            }
        }
    }

    @Test
    void failingContenderOrLoopSetupPropagatesPromptlyAndCleansUpAllThreads() {
        BitSet saved = Affinity.getAffinity();
        int pinCpu = saved.nextSetBit(0);
        // Failure propagation and shutdown also apply when the OS cannot pin threads.
        Runnable pinIfSupported = () -> {
            if (pinCpu >= 0) {
                BitSet single = new BitSet();
                single.set(pinCpu);
                Affinity.setAffinity(single);
            }
        };

        // 1. Contender setup failure
        long t0 = System.nanoTime();
        IllegalStateException contenderEx = assertThrows(IllegalStateException.class, () ->
                runCellWithHooks("fail-contender", false, 1L, 2, false, pinCpu, 1,
                        () -> { throw new IllegalArgumentException("injected-contender-setup-boom"); },
                        pinIfSupported));
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0) < 2_000L,
                "Contender setup failure must fail fast rather than timing out");
        assertNotNull(contenderEx.getCause());
        assertEquals("injected-contender-setup-boom", contenderEx.getCause().getMessage());
        assertEquals(saved, Affinity.getAffinity(), "Process affinity must be restored after contender failure");

        // 2. Event loop worker setup failure while 2 contenders are active
        long t1 = System.nanoTime();
        IllegalStateException loopEx = assertThrows(IllegalStateException.class, () ->
                runCellWithHooks("fail-loop", true, 1L, 2, true, pinCpu, 1,
                        pinIfSupported,
                        () -> { throw new IllegalArgumentException("injected-loop-setup-boom"); }));
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t1) < 2_000L,
                "Loop setup failure must fail fast rather than spinning indefinitely");
        assertNotNull(loopEx.getCause());
        assertEquals("injected-loop-setup-boom", loopEx.getCause().getMessage());
        assertEquals(saved, Affinity.getAffinity(), "Process affinity must be restored after loop failure");
    }
}
