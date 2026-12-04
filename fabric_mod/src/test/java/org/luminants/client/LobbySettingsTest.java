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
        assertFalse(restored.asJson().has("selectedTab"));
        assertEquals(0.42, restored.asJson().get("musicVolume").getAsDouble(), 0.001);
        assertTrue(restored.asJson().get("reducedMotion").getAsBoolean());
    }

    @Test void malformedSettingsFailClosedAndVolumeIsClamped() throws Exception {
        Path file = folder.resolve("config/luminants-ui.json");
        java.nio.file.Files.createDirectories(file.getParent());
        java.nio.file.Files.writeString(file, "{invalid");
        LobbySettings settings = new LobbySettings(file);
        assertFalse(settings.asJson().has("selectedTab"));
        JsonObject body = new JsonObject();
        body.addProperty("value", 12);
        assertTrue(settings.set("musicVolume", body));
        assertEquals(1, settings.asJson().get("musicVolume").getAsDouble());
        body.addProperty("value", -5);
        assertTrue(settings.set("uiVolume", body));
        assertEquals(0, settings.asJson().get("uiVolume").getAsDouble());
    }

    @Test void legacySelectedTabIsIgnoredButOtherPreferencesSurvive() throws Exception {
        Path file = folder.resolve("config/luminants-ui.json");
        java.nio.file.Files.createDirectories(file.getParent());
        java.nio.file.Files.writeString(file, "{\"selectedTab\":\"SETTINGS\",\"selectedMode\":\"sumo\",\"videoEnabled\":false}");
        LobbySettings settings = new LobbySettings(file);
        assertEquals("sumo", settings.mode());
        assertFalse(settings.asJson().has("selectedTab"));
        assertFalse(settings.asJson().get("videoEnabled").getAsBoolean());
        settings.setMode("boxing");
        assertFalse(java.nio.file.Files.readString(file).contains("selectedTab"));
    }

    @Test void batchRejectsUnknownAndOutOfRangeLobbySettingsBeforeSaving() {
        Path file = folder.resolve("config/luminants-ui.json");
        LobbySettings settings = new LobbySettings(file);
        JsonObject invalid = new JsonObject();
        invalid.addProperty("lobbyFrameRate", 45);
        invalid.addProperty("videoEnabled", false);
        invalid.addProperty("musicVolume", 42);
        assertFalse(settings.applyBatch(invalid));
        assertEquals(60, settings.lobbyFrameRate());
        assertTrue(settings.asJson().get("videoEnabled").getAsBoolean());
        assertFalse(java.nio.file.Files.exists(file));

        invalid.remove("musicVolume");
        assertTrue(settings.applyBatch(invalid));
        LobbySettings reloaded = new LobbySettings(file);
        assertEquals(45, reloaded.lobbyFrameRate());
        assertFalse(reloaded.asJson().get("videoEnabled").getAsBoolean());
        JsonObject unsupported = new JsonObject();
        unsupported.addProperty("lobbyFrameRate", 75);
        assertFalse(reloaded.applyBatch(unsupported));
        assertEquals(45, reloaded.lobbyFrameRate());
    }

    @Test void nativeLobbyFrameLimitAcceptsHighRefreshDisplaysAndPersists() {
        Path file = folder.resolve("config/luminants-ui.json");
        LobbySettings settings = new LobbySettings(file);
        for (int fps : new int[]{144, 165, 240}) {
            JsonObject change = new JsonObject();
            change.addProperty("lobbyFrameRate", fps);
            assertTrue(settings.applyBatch(change));
            assertEquals(fps, settings.lobbyFrameRate());
            assertEquals(fps, new LobbySettings(file).lobbyFrameRate());
        }
        JsonObject unsupported = new JsonObject();
        unsupported.addProperty("lobbyFrameRate", 241);
        assertFalse(settings.applyBatch(unsupported));
        assertEquals(240, settings.lobbyFrameRate());
    }
}
