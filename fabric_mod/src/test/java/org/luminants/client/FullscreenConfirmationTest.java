package org.luminants.client;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class FullscreenConfirmationTest {
    @Test void deadlineAndStaleIdsAreIndependentOfRendererTimers() {
        AtomicLong now = new AtomicLong(10_000L);
        FullscreenConfirmation guard = new FullscreenConfirmation(now::get);
        guard.start(false, true);
        var first = guard.pending();
        assertFalse(first.previous());
        assertTrue(first.target());
        assertNull(guard.take(first.id() + 1));
        assertThrows(IllegalStateException.class, () -> guard.start(true, false));
        now.addAndGet(11_999_000_000L);
        assertFalse(guard.expired());
        now.addAndGet(1_000_000L);
        assertTrue(guard.expired());
        assertEquals(first, guard.clear());
        guard.start(true, false);
        var second = guard.pending();
        assertTrue(second.id() > first.id());
        assertNull(guard.take(first.id()));
        assertEquals(second, guard.take(second.id()));
        assertFalse(guard.expired());
    }
}
