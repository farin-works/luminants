package org.luminants.client;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class LuminantsScreenInputTest {
    @Test void pointerUsesFramebufferCoordinatesEvenWithFractionalScale() {
        assertEquals(640, LuminantsScreen.physicalCoordinate(213.5, 427, 1280));
        assertEquals(1279, LuminantsScreen.physicalCoordinate(426.99, 427, 1280));
        assertEquals(-1, LuminantsScreen.physicalCoordinate(-0.01, 427, 1280));
        assertEquals(1280, LuminantsScreen.physicalCoordinate(427, 427, 1280));
    }

    @Test void unsupportedGlfwButtonsAreNotForwardedAsLeftClicks() {
        assertTrue(LuminantsScreen.supportedMouseButton(0));
        assertTrue(LuminantsScreen.supportedMouseButton(1));
        assertTrue(LuminantsScreen.supportedMouseButton(2));
        assertFalse(LuminantsScreen.supportedMouseButton(3));
        assertFalse(LuminantsScreen.supportedMouseButton(-1));
    }
}
