package org.luminants.client.ui.core;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class MotionTimelineTest {
    private static final class FakeClock implements MonotonicClock {
        long nanos;
        @Override public long nanoTime() { return nanos; }
        void atMillis(long millis) { nanos = millis * 1_000_000; }
    }

    @Test
    void independentPropertiesAdvanceAndRetargetWithoutAJump() {
        FakeClock clock = new FakeClock();
        try (MotionTimeline motion = new MotionTimeline(clock)) {
            motion.set("panel", 0);
            motion.set("opacity", 0);
            motion.animate("panel", 100, 200, 200, MotionEasing.LINEAR);
            motion.animate("opacity", 1, MotionToken.NORMAL, MotionEasing.LINEAR);
            clock.atMillis(100);
            assertEquals(0, motion.value("panel"), 1e-9); // 200ms delay
            assertEquals(100 / 240.0, motion.value("opacity"), 1e-9);
            clock.atMillis(250);
            assertEquals(25, motion.value("panel"), 1e-9);
            motion.animate("panel", 75, 0, 100, MotionEasing.LINEAR);
            assertEquals(25, motion.value("panel"), 1e-9);
            assertEquals(1, motion.activeCount());
            clock.atMillis(300);
            assertEquals(50, motion.value("panel"), 1e-9);
            assertTrue(motion.cancel("panel"));
            clock.atMillis(400);
            assertEquals(50, motion.value("panel"), 1e-9);
            assertFalse(motion.cancel("panel"));
        }
    }

    @Test
    void sequenceWaitsForEachDelayAndCancelAllStopsParallelBranches() {
        FakeClock clock = new FakeClock();
        MotionTimeline motion = new MotionTimeline(clock);
        motion.set("title", 0);
        motion.set("backdrop", 0);
        motion.sequence("title", List.of(
                new MotionTimeline.Cue(-24, 50, 100, MotionEasing.LINEAR),
                new MotionTimeline.Cue(0, 25, 100, MotionEasing.LINEAR)));
        motion.animate("backdrop", 1, MotionToken.BACKGROUND, MotionEasing.LINEAR);
        clock.atMillis(45);
        assertEquals(0, motion.value("title"));
        clock.atMillis(100);
        assertEquals(-12, motion.value("title"), 1e-8);
        clock.atMillis(160);
        assertEquals(-24, motion.value("title"), 1e-8);
        clock.atMillis(225);
        assertEquals(-12, motion.value("title"), 1e-8);
        assertTrue(motion.activeCount() == 2);
        motion.cancelAll();
        double frozen = motion.value("backdrop");
        clock.atMillis(500);
        assertEquals(-12, motion.value("title"), 1e-8);
        assertEquals(frozen, motion.value("backdrop"));
        assertEquals(0, motion.activeCount());
        motion.close();
        assertThrows(IllegalStateException.class, motion::tick);
    }

    @Test
    void reducedMotionSnapsEvenPendingDelaysAndDisabledValueStaysReadable() {
        FakeClock clock = new FakeClock();
        try (MotionTimeline motion = new MotionTimeline(clock)) {
            motion.set("slice", 0);
            motion.sequence("slice", List.of(
                    new MotionTimeline.Cue(30, 200, 120, MotionEasing.STANDARD),
                    new MotionTimeline.Cue(1, 500, 240, MotionEasing.IN_OUT)));
            assertEquals(0, motion.value("slice"));
            motion.reducedMotion(true);
            assertEquals(1, motion.value("slice"));
            assertEquals(0, motion.activeCount());
            motion.animate("slice", 2, MotionToken.PANEL, MotionEasing.STANDARD);
            assertEquals(2, motion.value("slice"));
            motion.reducedMotion(false);
            motion.animate("slice", 4, MotionToken.FAST, MotionEasing.LINEAR);
            clock.atMillis(80);
            assertEquals(3, motion.value("slice"), 1e-8);
        }
    }

    @Test
    void clockRegressionDoesNotReverseAnimationOrAffectEasing() {
        FakeClock clock = new FakeClock();
        try (MotionTimeline motion = new MotionTimeline(clock)) {
            motion.set("progress", 0);
            motion.animate("progress", 1, 0, 100, MotionEasing.IN_OUT);
            clock.atMillis(50);
            assertEquals(.5, motion.value("progress"), 1e-6);
            clock.atMillis(12);
            assertEquals(.5, motion.value("progress"), 1e-6);
            clock.atMillis(101);
            assertEquals(1, motion.value("progress"), 1e-8);
            assertFalse(motion.isAnimating("progress"));
        }
        assertEquals(0, MotionEasing.STANDARD.apply(-1));
        assertEquals(1, MotionEasing.STANDARD.apply(2));
        assertEquals(.5, MotionEasing.IN_OUT.apply(.5), 1e-6);
        assertTrue(MotionEasing.STANDARD.apply(.25) > .25); // canonical ease-out
        assertEquals(120, MotionToken.PRESS.milliseconds());
        assertEquals(440, MotionToken.BACKGROUND.milliseconds());
    }

    @Test
    void rejectsInvalidKeysAndNonsensicalDurations() {
        FakeClock clock = new FakeClock();
        try (MotionTimeline motion = new MotionTimeline(clock)) {
            assertThrows(IllegalArgumentException.class, () -> motion.set("", 1));
            assertThrows(IllegalArgumentException.class, () -> motion.set("x", Double.NaN));
            assertThrows(IllegalArgumentException.class, () -> motion.value("unregistered"));
            motion.set("x", 2);
            assertThrows(IllegalArgumentException.class,
                    () -> motion.animate("x", 3, -1, 100, MotionEasing.LINEAR));
            assertThrows(IllegalArgumentException.class,
                    () -> motion.sequence("x", List.of()));
        }
    }
}
