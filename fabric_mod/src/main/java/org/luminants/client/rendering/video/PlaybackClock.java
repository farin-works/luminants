package org.luminants.client.rendering.video;

/** Monotonic presentation clock. Pausing excludes elapsed wall time from playback. */
final class PlaybackClock {
    private boolean started;
    private boolean paused;
    private long anchorNanos;
    private long accumulatedNanos;

    void start(long nowNanos) {
        if (!started) {
            started = true;
            anchorNanos = nowNanos;
        }
    }

    void setPaused(boolean pause, long nowNanos) {
        if (paused == pause) return;
        if (started && !paused) accumulatedNanos += Math.max(0, nowNanos - anchorNanos);
        anchorNanos = nowNanos;
        paused = pause;
    }

    long elapsedMicros(long nowNanos) {
        if (!started) return 0;
        return (accumulatedNanos + (paused ? 0 : Math.max(0, nowNanos - anchorNanos))) / 1_000;
    }
}
