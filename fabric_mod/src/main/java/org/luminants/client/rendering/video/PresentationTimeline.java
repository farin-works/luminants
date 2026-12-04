package org.luminants.client.rendering.video;

/** Converts source microsecond timestamps to a monotonic timeline across repeat loops. */
final class PresentationTimeline {
    private final long nominalInterval;
    private long loopOffset;
    private long sourceOrigin;
    private long lastPts = -1;
    private boolean first = true;

    PresentationTimeline(long nominalInterval) {
        if (nominalInterval <= 0) throw new IllegalArgumentException("Invalid interval");
        this.nominalInterval = nominalInterval;
    }

    void nextLoop() {
        loopOffset = lastPts < 0 ? 0 : lastPts + nominalInterval;
        first = true;
    }

    long timestamp(long sourcePts) {
        if (first) {
            sourceOrigin = sourcePts;
            first = false;
        }
        long pts = loopOffset + Math.max(0, sourcePts - sourceOrigin);
        if (pts <= lastPts) pts = lastPts + nominalInterval;
        lastPts = pts;
        return pts;
    }
}
