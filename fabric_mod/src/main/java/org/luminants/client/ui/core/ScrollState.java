package org.luminants.client.ui.core;

/** Bounded vertical scroll position in the same logical units as the node. */
public final class ScrollState {
    private double viewportHeight;
    private double contentHeight;
    private double offset;

    public ScrollState(double viewportHeight, double contentHeight) {
        resize(viewportHeight, contentHeight);
    }

    public void resize(double newViewportHeight, double newContentHeight) {
        requireExtent(newViewportHeight);
        requireExtent(newContentHeight);
        viewportHeight = newViewportHeight;
        contentHeight = newContentHeight;
        offset = clamp(offset, 0, maximum());
    }

    public double viewportHeight() { return viewportHeight; }
    public double contentHeight() { return contentHeight; }
    public double offset() { return offset; }
    public double maximum() { return Math.max(0, contentHeight - viewportHeight); }

    public boolean scrollBy(double delta) {
        if (!Double.isFinite(delta)) throw new IllegalArgumentException("Scroll delta must be finite");
        return scrollTo(offset + delta);
    }

    public boolean scrollTo(double requested) {
        if (!Double.isFinite(requested)) throw new IllegalArgumentException("Scroll offset must be finite");
        double next = clamp(requested, 0, maximum());
        if (next == offset) return false;
        offset = next;
        return true;
    }

    /** Scroll the minimum needed to reveal [top,bottom] inside this viewport. */
    public boolean reveal(double top, double bottom) {
        if (!Double.isFinite(top) || !Double.isFinite(bottom) || bottom < top) {
            throw new IllegalArgumentException("Invalid visible content range");
        }
        if (top < offset) return scrollTo(top);
        if (bottom > offset + viewportHeight) {
            // A child larger than the viewport is aligned to its leading edge.
            return scrollTo(bottom - top > viewportHeight ? top : bottom - viewportHeight);
        }
        return false;
    }

    private static double clamp(double value, double lo, double hi) {
        return Math.max(lo, Math.min(hi, value));
    }

    private static void requireExtent(double value) {
        if (!Double.isFinite(value) || value < 0) {
            throw new IllegalArgumentException("Scroll extents must be finite and nonnegative");
        }
    }
}
