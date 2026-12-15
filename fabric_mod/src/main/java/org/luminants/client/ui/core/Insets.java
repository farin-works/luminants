package org.luminants.client.ui.core;

/** Physical or logical safe-area margins; side values use the caller's coordinate space. */
public record Insets(double left, double top, double right, double bottom) {
    public static final Insets NONE = new Insets(0, 0, 0, 0);

    public Insets {
        if (!Double.isFinite(left) || !Double.isFinite(top) || !Double.isFinite(right)
                || !Double.isFinite(bottom) || left < 0 || top < 0 || right < 0 || bottom < 0) {
            throw new IllegalArgumentException("Insets must be finite and nonnegative");
        }
    }
}
