/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.threads;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks how {@link DiskSpaceMonitor} handles {@code chronicle.disk.monitor.period}.
 * The property is read once, when the enum is initialised, so each case runs in a
 * fresh JVM. The child runs in an empty directory so the project's
 * {@code system.properties} (which sets the period to 1) is not loaded.
 */
class DiskSpaceMonitorPeriodTest {

    private static final String OK = "pollDiskSpace ok";
    private static final String DEFAULT_SCHEDULE = "scheduleAtFixedRate(10, 10, SECONDS)";

    @TempDir
    File workDir;

    @Test
    void defaultPeriodIsTenSeconds() throws Exception {
        String out = runChild(null);
        assertTrue(out.contains(OK), out);
        assertTrue(out.contains(DEFAULT_SCHEDULE), out);
    }

    @Test
    void zeroPeriodFallsBackToDefault() throws Exception {
        String out = runChild("0");
        assertTrue(out.contains(OK), out);
        assertTrue(out.contains(DEFAULT_SCHEDULE), out);
        assertTrue(out.contains("Ignoring chronicle.disk.monitor.period=0"), out);
    }

    @Test
    void negativePeriodFallsBackToDefault() throws Exception {
        String out = runChild("-5");
        assertTrue(out.contains(OK), out);
        assertTrue(out.contains(DEFAULT_SCHEDULE), out);
        assertTrue(out.contains("Ignoring chronicle.disk.monitor.period=-5"), out);
    }

    @Test
    void positivePeriodIsUsed() throws Exception {
        String out = runChild("3");
        assertTrue(out.contains(OK), out);
        assertTrue(out.contains("scheduleAtFixedRate(3, 3, SECONDS)"), out);
    }

    @Test
    void malformedPeriodUsesTheReleasedDefault() throws Exception {
        String out = runChild("10s");
        assertTrue(out.contains(OK), out);
        assertTrue(out.contains(DEFAULT_SCHEDULE), out);
        assertTrue(out.contains("Ignoring chronicle.disk.monitor.period=10s"), out);
    }

    @Test
    void blankPeriodWarnsAndUsesDefault() throws Exception {
        String out = runChild("   ");
        assertTrue(out.contains(OK), out);
        assertTrue(out.contains(DEFAULT_SCHEDULE), out);
        assertTrue(out.contains("Ignoring chronicle.disk.monitor.period="), out);
    }

    private String runChild(String period) throws IOException, InterruptedException {
        List<String> cmd = new ArrayList<>();
        cmd.add(System.getProperty("java.home") + File.separator + "bin" + File.separator + "java");
        if (period != null)
            cmd.add("-Dchronicle.disk.monitor.period=" + period);
        cmd.add("-cp");
        cmd.add(System.getProperty("java.class.path"));
        cmd.add(Child.class.getName());
        File childDir = new File(workDir, "child");
        assertTrue(childDir.isDirectory() || childDir.mkdirs(), "Failed to create empty child directory");
        File log = new File(workDir, "child.log");
        // Run inside a nested empty directory so Jvm.findAndLoadSystemProperties() cannot find
        // Chronicle-Threads/system.properties via "../system.properties" when java.io.tmpdir is the repo root.
        Process process = new ProcessBuilder(cmd).directory(childDir).redirectErrorStream(true).redirectOutput(log).start();
        try {
            assertTrue(process.waitFor(60, TimeUnit.SECONDS), "Disk monitor child exceeded 60 seconds");
            String output = new String(Files.readAllBytes(log.toPath()), StandardCharsets.UTF_8);
            assertEquals(0, process.exitValue(), output);
            return output;
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
            }
        }
    }

    /**
     * Prints the arguments of every {@code scheduleAtFixedRate} call so the parent can check them.
     */
    static final class RecordingExecutorFactory implements ExecutorFactory {
        @Override
        public ExecutorService acquireExecutorService(String name, int threads, boolean daemon) {
            return Executors.newFixedThreadPool(threads);
        }

        @Override
        public ScheduledExecutorService acquireScheduledExecutorService(String name, boolean daemon) {
            return new ScheduledThreadPoolExecutor(1, r -> {
                Thread t = new Thread(r, name);
                t.setDaemon(true);
                return t;
            }) {
                @Override
                public ScheduledFuture<?> scheduleAtFixedRate(Runnable command, long initialDelay, long period, TimeUnit unit) {
                    System.out.println("scheduleAtFixedRate(" + initialDelay + ", " + period + ", " + unit + ")");
                    return super.scheduleAtFixedRate(command, initialDelay, period, unit);
                }
            };
        }
    }

    static final class Child {
        public static void main(String[] args) {
            try {
                Threads.executorFactory(new RecordingExecutorFactory());
                DiskSpaceMonitor.INSTANCE.pollDiskSpace(new File("."));
                System.out.println(OK);
                System.out.flush();
                System.exit(0);
            } catch (Throwable t) {
                t.printStackTrace(System.out);
                System.out.flush();
                System.exit(1);
            }
        }
    }
}
