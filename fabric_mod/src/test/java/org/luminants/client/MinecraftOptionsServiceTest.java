package org.luminants.client;

import com.google.gson.JsonPrimitive;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class MinecraftOptionsServiceTest {
    @Test void advertisedDynamicBoundsAreUsedForValidation() {
        var wide = new MinecraftOptionsService.Bounds(0, 8);
        assertEquals(8, MinecraftOptionsService.parseValue("guiScale", new JsonPrimitive(8), wide));
        assertNull(MinecraftOptionsService.parseValue("guiScale", new JsonPrimitive(8), new MinecraftOptionsService.Bounds(0, 3)));
        assertNull(MinecraftOptionsService.parseValue("guiScale", new JsonPrimitive("2"), wide));
        assertThrows(ArithmeticException.class, () -> MinecraftOptionsService.parseValue("guiScale", new JsonPrimitive(2.5), wide));
    }

    @Test void callbacksRunPresetBeforeOverridesAndFullscreenLast() {
        assertTrue(MinecraftOptionsService.applyPriority("graphicsPreset") < MinecraftOptionsService.applyPriority("renderDistance"));
        assertTrue(MinecraftOptionsService.applyPriority("guiScale") < MinecraftOptionsService.applyPriority("fullscreen"));
    }
}
