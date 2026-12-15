package org.luminants.client.scene;

import org.junit.jupiter.api.Test;
import java.util.concurrent.atomic.AtomicLong;
import static org.junit.jupiter.api.Assertions.*;

class PreviewPoseTest {
    @Test void sameElapsedTimeIsIndependentOfFrameCount() {
        AtomicLong a = new AtomicLong(), b = new AtomicLong();
        PreviewPose first = new PreviewPose(a::get), second = new PreviewPose(b::get);
        first.sample(false, false);
        second.sample(false, false);
        for (int i = 1; i <= 10; i++) {
            a.set(i * 100_000_000L);
            first.sample(false, false);
        }
        b.set(1_000_000_000L);
        var actual = first.sample(false, false);
        var expected = second.sample(false, false);
        assertEquals(expected.bodyYaw(), actual.bodyYaw(), 0.001);
        assertEquals(expected.headYaw(), actual.headYaw(), 0.001);
        assertEquals(expected.breathingTicks(), actual.breathingTicks(), 0.001);
    }

    @Test void acceptanceIsSmoothAndDoesNotRepeatWhileHeld() {
        AtomicLong clock = new AtomicLong();
        PreviewPose reaction = new PreviewPose(clock::get), idle = new PreviewPose(clock::get);
        assertEquals(idle.sample(false, false), reaction.sample(false, true));
        clock.set(360_000_000L);
        assertEquals(9, reaction.sample(false, true).headPitch() - idle.sample(false, false).headPitch(), 0.001);
        clock.set(720_000_000L);
        assertEquals(idle.sample(false, false), reaction.sample(false, true));
        clock.set(1_100_000_000L);
        assertEquals(idle.sample(false, false), reaction.sample(false, true));
    }

    @Test void reducedMotionAndHiddenResetStopTimeline() {
        AtomicLong clock = new AtomicLong();
        PreviewPose pose = new PreviewPose(clock::get);
        var neutral = pose.sample(false, false);
        clock.set(5_000_000_000L);
        assertNotEquals(neutral, pose.sample(false, false));
        assertEquals(neutral, pose.sample(true, true));
        clock.set(60_000_000_000L);
        assertEquals(neutral, pose.sample(true, true));
        pose.reset();
        clock.set(120_000_000_000L);
        assertEquals(neutral, pose.sample(false, false));
    }
}
