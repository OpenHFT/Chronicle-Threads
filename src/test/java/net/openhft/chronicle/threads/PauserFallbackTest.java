/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.threads;

import net.openhft.chronicle.core.Jvm;
import net.openhft.chronicle.testframework.process.JavaProcessBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks what is logged when a pauser is replaced because there are too few processors. The choice is made
 * once per JVM, so each case runs in its own process with a set number of processors.
 */
@Timeout(60)
class PauserFallbackTest extends ThreadsTestCommon {
    private static final String PROPERTY = "-Dpauser.minProcessors=";

    @Test
    void eachKindReplacedBySleepyIsLoggedOnce() throws IOException, InterruptedException {
        assertEquals(lines(
                "LOG Using Pauser.sleepy() as not enough processors for Pauser.balanced(), have 3, needs 4+. " +
                        "It sleeps for up to 20 ms when idle. To use Pauser.balanced() set -Dpauser.minProcessors=3",
                "balanced -> PauserMode.sleepy",
                "balanced -> PauserMode.sleepy",
                "LOG Using Pauser.sleepy() as not enough processors for Pauser.timedBusy(), have 3, needs 8+. " +
                        "It sleeps for up to 20 ms when idle. To use Pauser.timedBusy() set -Dpauser.minProcessors=1",
                "timedBusy -> PauserMode.sleepy",
                "timedBusy -> PauserMode.sleepy",
                "sleepy -> PauserMode.sleepy"),
                run(3, 4, "balanced", "balanced", "timedBusy", "timedBusy", "sleepy"));
    }

    @Test
    void eachKindReplacedByBalancedIsLoggedOnce() throws IOException, InterruptedException {
        assertEquals(lines(
                "balanced -> PauserMode.balanced",
                "LOG Using Pauser.balanced() as not enough processors for Pauser.busy(), have 7, needs 8+. " +
                        "It sleeps for up to 20 ms when idle. To use Pauser.busy() set -Dpauser.minProcessors=3",
                "busy -> PauserMode.balanced",
                "LOG Using Pauser.balanced() as not enough processors for Pauser.yielding(), have 7, needs 8+. " +
                        "It sleeps for up to 20 ms when idle. To use Pauser.yielding() set -Dpauser.minProcessors=3",
                "yielding -> PauserMode.balanced",
                "busy -> PauserMode.balanced"),
                run(7, 4, "balanced", "busy", "yielding", "busy"));
    }

    @Test
    void oneProcessorIsTooFewForABusyPauser() throws IOException, InterruptedException {
        assertEquals(lines(
                "LOG Using Pauser.sleepy() as not enough processors for Pauser.busy(), have 1, needs 8+. " +
                        "It sleeps for up to 20 ms when idle. To use Pauser.balanced() set -Dpauser.minProcessors=1",
                "busy -> PauserMode.sleepy"),
                run(1, 4, "busy"));
        assertEquals(lines(
                "LOG Using Pauser.balanced() as not enough processors for Pauser.busy(), have 1, needs 2+. " +
                        "It sleeps for up to 20 ms when idle",
                "busy -> PauserMode.balanced"),
                run(1, 1, "busy"));
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3, 4, 5, 7})
    void theSettingLoggedKeepsThePauserNamed(int processors) throws IOException, InterruptedException {
        final String mode = processors < 4 ? "balanced" : "busy";
        for (String requested : new String[]{mode, "timedBusy"}) {
            final String logged = run(processors, 4, requested);
            final int start = logged.indexOf("To use Pauser.");
            assertTrue(start > 0, logged);
            final String[] advice = logged.substring(start, logged.indexOf('\n', start)).split("[.()=]");
            final String named = advice[1];
            final int minProcessors = Integer.parseInt(advice[advice.length - 1]);
            assertTrue(minProcessors > 0, logged);
            assertEquals(lines(named + " -> PauserMode." + named), run(processors, minProcessors, named));
        }
    }

    @Test
    void nothingIsLoggedWhenThePauserIsNotReplaced() throws IOException, InterruptedException {
        assertEquals(lines(
                "busy -> PauserMode.busy",
                "timedBusy -> PauserMode.timedBusy",
                "yielding -> PauserMode.yielding",
                "balanced -> PauserMode.balanced"),
                run(8, 4, "busy", "timedBusy", "yielding", "balanced"));
        assertEquals(lines("sleepy -> PauserMode.sleepy"), run(1, 4, "sleepy"));
    }

    private static String lines(String... lines) {
        return String.join("\n", lines) + "\n";
    }

    private static String run(int processors, int minProcessors, String... modes) throws IOException, InterruptedException {
        final Process process = JavaProcessBuilder.create(PauserCreator.class)
                .withJvmArguments("-XX:ActiveProcessorCount=" + processors, PROPERTY + minProcessors)
                .withProgramArguments(modes)
                .start();
        final List<String> output = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            for (String line; (line = reader.readLine()) != null; )
                if (line.startsWith("LOG ") || line.contains(" -> "))
                    output.add(line);
        }
        assertEquals(0, process.waitFor(), output::toString);
        return lines(output.toArray(new String[0]));
    }

    static class PauserCreator {
        public static void main(String[] args) {
            Jvm.setPerfExceptionHandler((clazz, message, thrown) -> System.out.println("LOG " + message));
            for (String mode : args) {
                final Pauser pauser = PauserMode.valueOf(mode).get();
                System.out.println(mode + " -> " + pauser);
            }
        }
    }
}
