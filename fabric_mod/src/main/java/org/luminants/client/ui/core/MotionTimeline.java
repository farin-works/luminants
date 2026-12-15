package org.luminants.client.ui.core;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Deterministic UI-only scalar timeline. One active track per property key.
 *
 * <p>All reads sample the injected monotonic clock. Retargeting first captures
 * the interpolated <em>current</em> value, then replaces the previous owner;
 * cancellation freezes it. Separate keys animate in parallel, while one key
 * supports a delayed sequence. Closing or reducing motion cancels pending
 * stages without scheduling callbacks or requiring a game render loop.
 */
public final class MotionTimeline implements AutoCloseable {
    /** One target with an optional preceding pause (both in milliseconds). */
    public record Cue(double target, long delayMillis, long durationMillis, MotionEasing easing) {
        public Cue {
            if (!Double.isFinite(target) || delayMillis < 0 || durationMillis < 0) {
                throw new IllegalArgumentException("Invalid cue target/duration");
            }
            Objects.requireNonNull(easing, "easing");
        }

        public static Cue of(double target, MotionToken duration, MotionEasing easing) {
            return new Cue(target, 0, Objects.requireNonNull(duration).milliseconds(), easing);
        }
    }

    private static final class Track {
        private final double initial;
        private final long startNanos;
        private final List<Cue> cues;
        private final double totalMillis;

        private Track(double initial, long startNanos, List<Cue> cues) {
            this.initial = initial;
            this.startNanos = startNanos;
            this.cues = List.copyOf(cues);
            double total = 0;
            for (Cue cue : cues) total += (double) cue.delayMillis() + cue.durationMillis();
            this.totalMillis = total;
        }

        private double finalValue() { return cues.getLast().target(); }

        private boolean complete(long nowNanos) {
            return elapsed(nowNanos) >= totalMillis;
        }

        private double elapsed(long nowNanos) {
            // Double subtraction avoids long-overflow around nanoTime's origin.
            return Math.max(0, ((double) nowNanos - (double) startNanos) / 1_000_000);
        }

        private double value(long nowNanos) {
            double elapsed = elapsed(nowNanos);
            double current = initial;
            for (Cue cue : cues) {
                if (elapsed < cue.delayMillis()) return current;
                elapsed -= cue.delayMillis();
                if (cue.durationMillis() == 0) {
                    current = cue.target();
                    continue;
                }
                if (elapsed < cue.durationMillis()) {
                    return current + (cue.target() - current)
                            * cue.easing().apply(elapsed / cue.durationMillis());
                }
                current = cue.target();
                elapsed -= cue.durationMillis();
            }
            return current;
        }
    }

    private final MonotonicClock clock;
    private final Map<String, Double> values = new HashMap<>();
    private final Map<String, Track> active = new HashMap<>();
    private long sampledNanos;
    private boolean reducedMotion;
    private boolean closed;

    public MotionTimeline(MonotonicClock clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
        this.sampledNanos = clock.nanoTime();
    }

    public MotionTimeline() { this(MonotonicClock.system()); }

    /** Register or immediately override a value; cancels its previous track. */
    public void set(String key, double value) {
        checkOpen();
        requireKey(key);
        requireValue(value);
        active.remove(key);
        values.put(key, value);
    }

    public double value(String key) {
        checkOpen();
        sample();
        Double value = values.get(key);
        if (value == null) throw new IllegalArgumentException("Unregistered motion key: " + key);
        return value;
    }

    public void animate(String key, double target, MotionToken token, MotionEasing easing) {
        animate(key, target, 0, Objects.requireNonNull(token).milliseconds(), easing);
    }

    /** Replace the active track for this property without a jump. */
    public void animate(String key, double target, long delayMillis,
                        long durationMillis, MotionEasing easing) {
        sequence(key, List.of(new Cue(target, delayMillis, durationMillis, easing)));
    }

    /** Stage cues in order; different property keys remain independent/parallel. */
    public void sequence(String key, List<Cue> cues) {
        checkOpen();
        requireKey(key);
        Objects.requireNonNull(cues, "cues");
        if (cues.isEmpty()) throw new IllegalArgumentException("A timeline needs at least one cue");
        List<Cue> checked = new ArrayList<>(cues.size());
        for (Cue cue : cues) checked.add(Objects.requireNonNull(cue));
        long now = sample();
        Double current = values.get(key);
        if (current == null) throw new IllegalArgumentException("Unregistered motion key: " + key);
        active.remove(key); // single owner even when replacing a pending sequence
        Track track = new Track(current, now, checked);
        if (reducedMotion || track.totalMillis == 0) {
            values.put(key, track.finalValue());
        } else {
            active.put(key, track);
        }
    }

    public boolean cancel(String key) {
        checkOpen();
        sample();
        return active.remove(key) != null;
    }

    public void cancelAll() {
        checkOpen();
        sample();
        active.clear();
    }

    public void reducedMotion(boolean enabled) {
        checkOpen();
        sample();
        reducedMotion = enabled;
        if (enabled) {
            active.forEach((key, track) -> values.put(key, track.finalValue()));
            active.clear();
        }
    }

    public boolean reducedMotion() { return reducedMotion; }

    public boolean isAnimating(String key) {
        checkOpen();
        sample();
        return active.containsKey(key);
    }

    public int activeCount() {
        checkOpen();
        sample();
        return active.size();
    }

    /** Advance values to the (clamped) current clock reading. */
    public void tick() { checkOpen(); sample(); }

    @Override
    public void close() {
        if (closed) return;
        sample();
        active.clear();
        closed = true;
    }

    private long sample() {
        long observed = clock.nanoTime();
        // Preserve monotonic state even if a test clock or platform source slips backwards.
        if (observed > sampledNanos) sampledNanos = observed;
        long now = sampledNanos;
        var iterator = active.entrySet().iterator();
        while (iterator.hasNext()) {
            var entry = iterator.next();
            Track track = entry.getValue();
            values.put(entry.getKey(), track.value(now));
            if (track.complete(now)) iterator.remove();
        }
        return now;
    }

    private static void requireKey(String key) {
        if (key == null || key.isBlank()) throw new IllegalArgumentException("Motion key required");
    }

    private static void requireValue(double value) {
        if (!Double.isFinite(value)) throw new IllegalArgumentException("Motion value must be finite");
    }

    private void checkOpen() {
        if (closed) throw new IllegalStateException("Motion timeline is closed");
    }
}
