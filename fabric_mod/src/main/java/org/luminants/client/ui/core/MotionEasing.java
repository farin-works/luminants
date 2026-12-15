package org.luminants.client.ui.core;

/** Solves canonical CSS cubic-bezier progress, including the time (x) curve. */
public enum MotionEasing {
    LINEAR(0, 0, 1, 1),
    STANDARD(.22, 1, .36, 1),
    IN_OUT(.65, 0, .35, 1);

    private final double x1, y1, x2, y2;

    MotionEasing(double x1, double y1, double x2, double y2) {
        this.x1 = x1;
        this.y1 = y1;
        this.x2 = x2;
        this.y2 = y2;
    }

    public double apply(double elapsedRatio) {
        if (!Double.isFinite(elapsedRatio)) throw new IllegalArgumentException("Invalid progress");
        if (elapsedRatio <= 0) return 0;
        if (elapsedRatio >= 1) return 1;
        if (this == LINEAR) return elapsedRatio;
        double low = 0, high = 1;
        for (int i = 0; i < 32; i++) {
            double midpoint = (low + high) * .5;
            if (bezier(midpoint, x1, x2) < elapsedRatio) low = midpoint;
            else high = midpoint;
        }
        return bezier((low + high) * .5, y1, y2);
    }

    private static double bezier(double time, double first, double second) {
        double inverse = 1 - time;
        return 3 * inverse * inverse * time * first
                + 3 * inverse * time * time * second + time * time * time;
    }
}
