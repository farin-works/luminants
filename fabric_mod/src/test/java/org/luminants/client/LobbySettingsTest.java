package org.luminants.client;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class LobbySettingsTest {
    @TempDir Path folder;

    @Test void preferencesPersistAndRejectUnsupportedActions() {
        Path file = folder.resolve("config/luminants-ui.json");
        LobbySettings settings = new LobbySettings(file);
        assertEquals("vanilla_end_game", settings.mode());
        settings.setMode("sumo");
        settings.setTab("PROFILE");
        settings.setMode("unauthorized");
        JsonObject body = new JsonObject();
        body.addProperty("value", 0.42);
        assertTrue(settings.set("musicVolume", body));
        body.addProperty("value", true);
        assertTrue(settings.set("reducedMotion", body));
        assertFalse(settings.set("unknownSetting", body));
        assertEquals("sumo", settings.mode());

        LobbySettings restored = new LobbySettings(file);
        assertEquals("sumo", restored.mode());
        assertEquals("PROFILE", restored.tab());
        assertEquals(0.42, restored.asJson().get("musicVolume").getAsDouble(), 0.001);
        assertTrue(restored.asJson().get("reducedMotion").getAsBoolean());
    }

    @Test void malformedSettingsFailClosedAndVolumeIsClamped() throws Exception {
        Path file = folder.resolve("config/luminants-ui.json");
        java.nio.file.Files.createDirectories(file.getParent());
        java.nio.file.Files.writeString(file, "{invalid");
        LobbySettings settings = new LobbySettings(file);
        assertEquals("PLAY", settings.tab());
        JsonObject body = new JsonObject();
        body.addProperty("value", 12);
        assertTrue(settings.set("musicVolume", body));
        assertEquals(1, settings.asJson().get("musicVolume").getAsDouble());
        body.addProperty("value", -5);
        assertTrue(settings.set("uiVolume", body));
        assertEquals(0, settings.asJson().get("uiVolume").getAsDouble());
    }
}
