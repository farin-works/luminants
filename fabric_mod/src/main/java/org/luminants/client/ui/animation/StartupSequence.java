package org.luminants.client.ui.animation;

/** Monotonic, client-thread-only startup transition. */
public final class StartupSequence {
    public enum Stage { AUTHORIZING, REVEALING, READY, RECONNECTING, ERROR }
    private final long started;
    private long revealStarted;
    private boolean revealing;
    private boolean shown;
    private Stage stage = Stage.AUTHORIZING;

    public StartupSequence() { this(System.nanoTime()); }

    public StartupSequence(long started) { this.started = started; }

    public Stage update(boolean verified, boolean error, boolean reconnecting, boolean reduced, long now) {
        if (error || !verified) {
            // Authentication must remain valid throughout the reveal.
            revealing = false;
            if (error) return stage = Stage.ERROR;
            return stage = shown || reconnecting ? Stage.RECONNECTING : Stage.AUTHORIZING;
        }
        if (shown) return stage = Stage.READY;
        if (now - started < 4_000_000_000L) return stage = Stage.AUTHORIZING;
        if (!revealing) { revealStarted = now; revealing = true; }
        if (!reduced && now - revealStarted < 440_000_000L) return stage = Stage.REVEALING;
        shown = true;
        return stage = Stage.READY;
    }

    public Stage stage() { return stage; }
    public boolean shown() { return shown; }
    public float reveal(long now) {
        if (stage == Stage.READY || shown) return 1;
        if (stage != Stage.REVEALING) return 0;
        return Math.max(0, Math.min(1, (now - revealStarted) / 440_000_000f));
    }
}
