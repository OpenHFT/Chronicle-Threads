/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.threads;

import net.openhft.chronicle.core.Jvm;
import net.openhft.chronicle.core.threads.EventHandler;
import net.openhft.chronicle.core.threads.HandlerPriority;
import net.openhft.chronicle.testframework.process.JavaProcessBuilder;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class ReplicationEventPauseTimeTest {
    @ParameterizedTest
    @CsvSource({"0,", "0,false", "0,true", "1,true", "20,true"})
    void configuresBothLoopTypesInAFreshJvm(int millis, String property) throws InterruptedException {
        String pause = "-DreplicationEventPauseTime=" + millis;
        String[] properties = property == null ? new String[]{pause}
                : new String[]{pause, "-Dchronicle.threads.yieldAtZero=" + property};
        Process process = JavaProcessBuilder.create(Probe.class).withJvmArguments(properties)
                .withProgramArguments(Integer.toString(millis), property == null ? "unset" : property).start();
        try {
            assertTrue(process.waitFor(30, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue(), () -> JavaProcessBuilder.getProcessStdOut(process)
                    + JavaProcessBuilder.getProcessStdErr(process));
        } finally {
            process.destroyForcibly();
        }
    }

    public static class Probe {
        public static void main(String[] args) throws IllegalAccessException {
            if ("unset".equals(args[1]))
                System.clearProperty("chronicle.threads.yieldAtZero");
            int millis = Integer.parseInt(args[0]);
            boolean yielding = millis == 0 && Boolean.parseBoolean(args[1]);
            Pauser expected = Pauser.balancedUpToMillis(millis);
            if (millis == 0) {
                Pauser legacy = Pauser.SLEEPY ? Pauser.sleepy()
                        : new LongPauser(Pauser.MIN_BUSY, 800, 200, 0, TimeUnit.MICROSECONDS);
                assertEquals((yielding ? Pauser.yielding() : legacy).toString(), expected.toString());
            }
            int interval = yielding ? 1 : millis;
            checkLoops(EventGroup.builder(), expected, expected, interval);
            Pauser replication = new YieldingPauser(5);
            Pauser concurrent = new YieldingPauser(10);
            checkLoops(EventGroup.builder().withReplicationPauser(replication)
                    .withConcurrentPauserSupplier(() -> concurrent), replication, concurrent, interval);
        }

        private static void checkLoops(EventGroupBuilder builder, Pauser expectedReplication,
                                       Pauser expectedConcurrent, int interval) throws IllegalAccessException {
            try (EventGroup group = builder.withConcurrentThreadsNum(1)
                    .withPriorities(HandlerPriority.REPLICATION, HandlerPriority.CONCURRENT).build()) {
                group.addHandler(handler(HandlerPriority.REPLICATION));
                group.addHandler(handler(HandlerPriority.CONCURRENT));
                VanillaEventLoop replication = (VanillaEventLoop) Jvm.getField(EventGroup.class, "replication").get(group);
                List<?> loops = (List<?>) Jvm.getField(EventGroup.class, "concThreads").get(group);
                VanillaEventLoop concurrent = (VanillaEventLoop) loops.get(0);
                assertEquals(expectedReplication.toString(), replication.pauser.toString());
                assertEquals(expectedConcurrent.toString(), concurrent.pauser.toString());
                assertEquals(interval, replication.timerIntervalMS());
                assertEquals(interval, concurrent.timerIntervalMS());
            }
        }

        private static EventHandler handler(HandlerPriority priority) {
            return new EventHandler() {
                @Override
                public HandlerPriority priority() {
                    return priority;
                }

                @Override
                public boolean action() {
                    return false;
                }
            };
        }
    }
}
