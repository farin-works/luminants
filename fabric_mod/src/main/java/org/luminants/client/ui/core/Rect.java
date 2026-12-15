package org.luminants.client.ui.core;

/** Immutable, axis-aligned rectangle in logical UI coordinates. Edges are half-open. */
public record Rect(double x, double y, double width, double height) {
    public Rect {
        if (!Double.isFinite(x) || !Double.isFinite(y)
                || !Double.isFinite(width) || !Double.isFinite(height)
                || width < 0 || height < 0) {
            throw new IllegalArgumentException("Rect requires finite coordinates and nonnegative extent");
        }
    }

    public double right() { return x + width; }
    public double bottom() { return y + height; }
    public boolean isEmpty() { return width == 0 || height == 0; }

    /** Left/top inclusive, right/bottom exclusive: adjacent hit regions never overlap. */
    public boolean contains(double px, double py) {
        return !isEmpty() && Double.isFinite(px) && Double.isFinite(py)
                && px >= x && py >= y && px < right() && py < bottom();
    }

    public boolean intersects(Rect other) {
        return !isEmpty() && !other.isEmpty() && x < other.right() && right() > other.x
                && y < other.bottom() && bottom() > other.y;
    }

    public Rect intersect(Rect other) {
        double nx = Math.max(x, other.x);
        double ny = Math.max(y, other.y);
        return new Rect(nx, ny,
                Math.max(0, Math.min(right(), other.right()) - nx),
                Math.max(0, Math.min(bottom(), other.bottom()) - ny));
    }

    public Rect translate(double dx, double dy) {
        return new Rect(x + dx, y + dy, width, height);
    }

    /** Shrink equally on opposing sides, saturating at an empty rect. */
    public Rect inset(double horizontal, double vertical) {
        if (!Double.isFinite(horizontal) || !Double.isFinite(vertical)
                || horizontal < 0 || vertical < 0) {
            throw new IllegalArgumentException("Insets must be finite and nonnegative");
        }
        double nw = Math.max(0, width - 2 * horizontal);
        double nh = Math.max(0, height - 2 * vertical);
        return new Rect(x + Math.min(horizontal, width / 2),
                y + Math.min(vertical, height / 2), nw, nh);
    }
}
