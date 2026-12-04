package org.luminants.client.rendering.video;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class VideoTimingTest {
    @Test
    void presentationClockExcludesPausedWallTime() {
        PlaybackClock clock = new PlaybackClock();
        clock.start(1_000_000_000L);
        assertEquals(100_000, clock.elapsedMicros(1_100_000_000L));
        clock.setPaused(true, 1_100_000_000L);
        assertEquals(100_000, clock.elapsedMicros(4_100_000_000L));
        clock.setPaused(false, 4_100_000_000L);
        assertEquals(133_000, clock.elapsedMicros(4_133_000_000L));
        clock.start(9_000_000_000L);
        assertEquals(200_000, clock.elapsedMicros(4_200_000_000L));
    }

    @Test
    void clockCanStartWhilePaused() {
        PlaybackClock clock = new PlaybackClock();
        clock.setPaused(true, 5);
        clock.start(1_000_000);
        assertEquals(0, clock.elapsedMicros(10_000_000));
        clock.setPaused(false, 10_000_000);
        assertEquals(5_000, clock.elapsedMicros(15_000_000));
    }

    @Test
    void loopPreservesActualSourceTimingAndNeverRewinds() {
        PresentationTimeline timeline = new PresentationTimeline(33_333);
        timeline.nextLoop();
        assertEquals(0, timeline.timestamp(10_000));
        assertEquals(33_000, timeline.timestamp(43_000));
        assertEquals(67_000, timeline.timestamp(77_000));
        timeline.nextLoop();
        assertEquals(100_333, timeline.timestamp(0));
        assertEquals(133_333, timeline.timestamp(33_000));
        // An invalid repeated source timestamp cannot move playback backward.
        assertEquals(166_666, timeline.timestamp(33_000));
    }
}
