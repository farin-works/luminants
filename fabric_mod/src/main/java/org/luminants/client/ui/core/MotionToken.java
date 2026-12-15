package org.luminants.client.ui.core;

/** Milliseconds from luminants.tokens.css / INGAME.md. */
public enum MotionToken {
    PRESS(120), FAST(160), NORMAL(240), PANEL(280), BACKGROUND(440);

    private final long milliseconds;

    MotionToken(long milliseconds) { this.milliseconds = milliseconds; }

    public long milliseconds() { return milliseconds; }
}
