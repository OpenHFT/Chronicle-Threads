/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.threads;

import net.openhft.chronicle.core.threads.EventLoop;
import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class EventGroupStartupDeadlineTest extends ThreadsTestCommon {
    @Test
    void acceptsStartupObservedWhenThePauseTimesOut() throws Exception {
        EventLoop loop = mock(EventLoop.class);
        TimingPauser pauser = mock(TimingPauser.class);
        when(loop.isAlive()).thenReturn(false, true);
        doThrow(new TimeoutException("pause expired")).when(pauser).pause(anyLong(), eq(TimeUnit.MILLISECONDS));
        try (EventGroup group = EventGroup.builder().build()) {
            group.waitToStart(loop, pauser);
        }
        verify(loop, times(2)).isAlive();
        assertEquals(0, countExceptions("Timed out waiting for start"));
    }

    @Test
    void retainsTheTimeoutWhenTheLoopHasNotStarted() throws Exception {
        EventLoop loop = mock(EventLoop.class);
        TimingPauser pauser = mock(TimingPauser.class);
        TimeoutException expired = new TimeoutException("pause expired");
        doThrow(expired).when(pauser).pause(anyLong(), eq(TimeUnit.MILLISECONDS));
        expectException("Timed out waiting for start");
        try (EventGroup group = EventGroup.builder().build()) {
            TimeoutException failure = assertThrows(TimeoutException.class, () -> group.waitToStart(loop, pauser));
            assertSame(expired, failure.getCause());
        }
        verify(loop, times(2)).isAlive();
    }

    @Test
    void doesNotPauseAnAlreadyStartedLoop() {
        EventLoop loop = mock(EventLoop.class);
        TimingPauser pauser = mock(TimingPauser.class);
        when(loop.isAlive()).thenReturn(true);
        try (EventGroup group = EventGroup.builder().build()) {
            group.waitToStart(loop, pauser);
        }
        verifyNoInteractions(pauser);
    }
}
