package org.luminants.client.ui.core;

/**
 * Responsive logical frames for the Luminants main composition.
 * Coordinates remain 1920x1080 reference units regardless of display size.
 * All critical rectangles stay inside the 80x48 safe design inset.
 */
public final class UiLayout {
    private UiLayout() { }

    public record Frames(Rect safe, Rect header, Rect hero, Rect scene, Rect profile,
                         Rect primaryAction, Rect scrollViewport, boolean compact) { }

    public static Frames layout(CanvasTransform canvas) {
        if (canvas == null) throw new IllegalArgumentException("Canvas is required");
        Rect safe = new Rect(80, 48, 1760, 984);
        Rect header = new Rect(80, 48, 1760, 72);
        if (canvas.compact()) {
            // Profile becomes a small header affordance. Hero may scroll without
            // making the foreground player or the primary CTA inaccessible.
            return new Frames(safe, header,
                    new Rect(80, 160, 920, 790),
                    new Rect(1050, 175, 690, 705),
                    new Rect(1570, 60, 250, 48),
                    new Rect(80, 872, 320, 64),
                    new Rect(80, 170, 920, 680), true);
        }
        double gap = 24;
        double column = (safe.width() - gap * 11) / 12;
        double stride = column + gap;
        return new Frames(safe, header,
                new Rect(80, 176, column * 4 + gap * 3, 762),
                new Rect(80 + stride * 4, 142, column * 6 + gap * 5, 818),
                new Rect(80 + stride * 10, 203, column * 2 + gap, 540),
                new Rect(80, 857, 320, 64),
                new Rect(80, 176, column * 4 + gap * 3, 760), false);
    }
}
