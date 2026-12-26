/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.threads;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CyclicBarrier;

import static org.junit.jupiter.api.Assertions.*;

class HandlerAdderFailureTest {
    @Test
    void reportsSupplierExceptionWithoutHanging() {
        checkFailure(new IllegalStateException("supplier failed"));
    }

    @Test
    void reportsSupplierErrorWithoutHanging() {
        checkFailure(new AssertionError("supplier failed"));
    }

    @Test
    void stopPreservesInterruption() {
        EventLoopConcurrencyStressTest.HandlerAdder adder = new EventLoopConcurrencyStressTest.HandlerAdder(
                null, new CyclicBarrier(1), () -> null);
        Thread.currentThread().interrupt();
        try {
            RuntimeException failure = assertThrows(RuntimeException.class, adder::stopAddingHandlers);
            assertTrue(failure.getCause() instanceof InterruptedException);
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    private static void checkFailure(Throwable original) {
        EventLoopConcurrencyStressTest.HandlerAdder adder = new EventLoopConcurrencyStressTest.HandlerAdder(
                null, new CyclicBarrier(1), () -> {
                    if (original instanceof Error)
                        throw (Error) original;
                    throw (RuntimeException) original;
                });
        adder.run();
        AssertionError reported = assertThrows(AssertionError.class, adder::stopAddingHandlers);
        assertSame(original, reported.getCause());
    }
}
