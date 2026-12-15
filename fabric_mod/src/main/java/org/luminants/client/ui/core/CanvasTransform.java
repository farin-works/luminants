package org.luminants.client.ui.core;

/**
 * Uniform reference-to-GUI transformation for 1920x1080 layouts.
 *
 * <p>Inputs are Minecraft's <em>already scaled GUI</em> width/height, not raw
 * framebuffer pixels; use the same mapping for rendering and mouse input.
 * The frame is centred in the supplied safe area. Ultrawide gutters can be
 * used for scene art, but critical UI stays in the frame. Pixel coordinates
 * outside the frame map outside the reference rectangle (no clamping).
 */
public final class CanvasTransform {
    public static final double REFERENCE_WIDTH = 1920;
    public static final double REFERENCE_HEIGHT = 1080;

    private final Rect safeBounds;
    private final Rect frame;
    private final double scale;
    private final boolean compact;

    private CanvasTransform(Rect safeBounds, Rect frame, double scale, boolean compact) {
        this.safeBounds = safeBounds;
        this.frame = frame;
        this.scale = scale;
        this.compact = compact;
    }

    public static CanvasTransform fit(double guiWidth, double guiHeight, Insets safeInsets) {
        if (!Double.isFinite(guiWidth) || !Double.isFinite(guiHeight)
                || guiWidth <= 0 || guiHeight <= 0 || safeInsets == null) {
            throw new IllegalArgumentException("GUI dimensions must be finite and positive");
        }
        double usableWidth = guiWidth - safeInsets.left() - safeInsets.right();
        double usableHeight = guiHeight - safeInsets.top() - safeInsets.bottom();
        if (usableWidth <= 0 || usableHeight <= 0) {
            throw new IllegalArgumentException("Safe insets leave no drawable area");
        }
        double fit = Math.min(usableWidth / REFERENCE_WIDTH, usableHeight / REFERENCE_HEIGHT);
        Rect safe = new Rect(safeInsets.left(), safeInsets.top(), usableWidth, usableHeight);
        Rect frame = new Rect(safe.x() + (usableWidth - REFERENCE_WIDTH * fit) / 2,
                safe.y() + (usableHeight - REFERENCE_HEIGHT * fit) / 2,
                REFERENCE_WIDTH * fit, REFERENCE_HEIGHT * fit);
        // Compact is a composition choice, not an arbitrary font-scale multiplier.
        boolean compact = fit < .65 || usableWidth / usableHeight < 1.55;
        return new CanvasTransform(safe, frame, fit, compact);
    }

    public Rect safeBounds() { return safeBounds; }
    public Rect frame() { return frame; }
    public double scale() { return scale; }
    public boolean compact() { return compact; }

    public double toGuiX(double referenceX) { return frame.x() + referenceX * scale; }
    public double toGuiY(double referenceY) { return frame.y() + referenceY * scale; }
    public double toReferenceX(double guiX) { return (guiX - frame.x()) / scale; }
    public double toReferenceY(double guiY) { return (guiY - frame.y()) / scale; }

    public Rect toGui(Rect logical) {
        return new Rect(toGuiX(logical.x()), toGuiY(logical.y()),
                logical.width() * scale, logical.height() * scale);
    }

    public Rect toReference(Rect gui) {
        return new Rect(toReferenceX(gui.x()), toReferenceY(gui.y()),
                gui.width() / scale, gui.height() / scale);
    }

    /** Convert an absolute GUI clip to a reference clip before hit testing. */
    public Rect referenceClip(Rect guiClip) {
        return toReference(guiClip.intersect(frame));
    }
}
