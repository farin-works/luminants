package org.luminants.client.rendering.effects;

/** Normalized texture coordinates for a centered cover crop, with optional zoom. */
public record CoverCrop(float u0, float v0, float u1, float v1) {
    public static CoverCrop of(int imageWidth, int imageHeight, int width, int height, float zoom) {
        if (imageWidth <= 0 || imageHeight <= 0 || width <= 0 || height <= 0) {
            throw new IllegalArgumentException("Non-positive image or viewport size");
        }
        double imageAspect = (double) imageWidth / imageHeight;
        double viewportAspect = (double) width / height;
        double scale = Float.isFinite(zoom) ? Math.max(1.0, zoom) : 1.0;
        float halfU = (float) (0.5 * Math.min(1.0, viewportAspect / imageAspect) / scale);
        float halfV = (float) (0.5 * Math.min(1.0, imageAspect / viewportAspect) / scale);
        return new CoverCrop(0.5f - halfU, 0.5f - halfV, 0.5f + halfU, 0.5f + halfV);
    }
}
