package org.luminants.client.scene;

import java.util.Objects;
import java.util.function.LongSupplier;

/** Frame-rate independent, UI-only pose. Feet remain at the same height. */
public final class PreviewPose {
    public record Sample(float bodyYaw, float headYaw, float headPitch, float breathingTicks) {}

    private final LongSupplier clock;
    private boolean running;
    private long previous;
    private double elapsed;
    private double reactionStart = Double.NEGATIVE_INFINITY;
    private boolean acceptedLast;

    public PreviewPose(LongSupplier clock) {
        this.clock = Objects.requireNonNull(clock);
    }

    public Sample sample(boolean reduced, boolean accepted) {
        long now = clock.getAsLong();
        if (reduced) {
            reset();
            acceptedLast = accepted;
            return new Sample(180f, 0f, 0f, 0f);
        }
        if (running) {
            // Double subtraction cannot overflow when the nanoTime origin wraps.
            elapsed += Math.max(0.0, (double) now - (double) previous) / 1_000_000_000.0;
        }
        running = true;
        previous = now;
        if (accepted && !acceptedLast && elapsed - reactionStart >= 0.72) reactionStart = elapsed;
        acceptedLast = accepted;

        double phase = elapsed * Math.PI * 2.0;
        double reactionTime = elapsed - reactionStart;
        double reaction = reactionTime >= 0 && reactionTime < 0.72
                ? Math.pow(Math.sin(Math.PI * reactionTime / 0.72), 2) : 0;
        return new Sample(
                (float) (180 + 7 * Math.sin(phase / 8) + 4 * reaction),
                (float) (6 * Math.sin(phase / 5.5) - 4 * reaction),
                (float) (1.8 * Math.sin(phase / 3.8) + 9 * reaction),
                (float) (elapsed * 20.0));
    }

    /** Call whenever the preview is hidden. The next visible frame starts fresh. */
    public void reset() {
        running = false;
        elapsed = 0;
        reactionStart = Double.NEGATIVE_INFINITY;
        acceptedLast = false;
    }
}
