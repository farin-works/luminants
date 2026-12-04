package org.luminants.client.rendering.effects;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class CoverCropTest {
    @Test
    void centeredCoverPreservesAspectAndZoom() {
        assertEquals(new CoverCrop(0, 0, 1, 1), CoverCrop.of(1920, 1080, 1920, 1080, 1));
        CoverCrop narrow = CoverCrop.of(1920, 1080, 800, 600, 1);
        assertEquals(0.125f, narrow.u0(), 0.0001f);
        assertEquals(0.875f, narrow.u1(), 0.0001f);
        assertEquals(0, narrow.v0(), 0.0001f);
        assertEquals(1, narrow.v1(), 0.0001f);
        CoverCrop zoom = CoverCrop.of(1920, 1080, 1920, 1080, 2);
        assertEquals(new CoverCrop(0.25f, 0.25f, 0.75f, 0.75f), zoom);
    }

    @Test
    void widescreenCropsVerticallyAndInvalidZoomDoesNotEscapeTexture() {
        CoverCrop wide = CoverCrop.of(1920, 1080, 2560, 1080, 1);
        assertEquals(0, wide.u0(), 0.0001f);
        assertEquals(1, wide.u1(), 0.0001f);
        assertEquals(0.125f, wide.v0(), 0.0001f);
        assertEquals(0.875f, wide.v1(), 0.0001f);
        assertEquals(new CoverCrop(0, 0, 1, 1),
                CoverCrop.of(1920, 1080, 1920, 1080, Float.NaN));
        assertThrows(IllegalArgumentException.class, () -> CoverCrop.of(1920, 1080, 0, 10, 1));
    }
}
