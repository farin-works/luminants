package org.luminants.client;

import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class SettingsDraftTest {
    @Test
    void draggingEditsDraftWithoutChangingConfirmedState() {
        SettingsDraft draft = new SettingsDraft(snapshot(2, 12, 60));
        draft.edit(true, "renderDistance", new JsonPrimitive(18));
        draft.edit(false, "lobbyFrameRate", new JsonPrimitive(120));

        assertTrue(draft.dirty());
        assertEquals(18, draft.value(true, "renderDistance").getAsInt());
        assertEquals(18, draft.nativeChanges().get("renderDistance").getAsInt());
        assertEquals(120, draft.lobbyChanges().get("lobbyFrameRate").getAsInt());
        draft.cancel();
        assertFalse(draft.dirty());
        assertEquals(12, draft.value(true, "renderDistance").getAsInt());
        assertEquals(60, draft.value(false, "lobbyFrameRate").getAsInt());
    }

    @Test
    void resetCategoryChangesOnlyRelevantDraft() {
        SettingsDraft draft = new SettingsDraft(snapshot(2, 24, 90));
        draft.edit(false, "musicVolume", new JsonPrimitive(.15));
        draft.reset(SettingsDraft.Category.GRAPHICS);
        assertEquals(12, draft.value(true, "renderDistance").getAsInt());
        assertEquals(60, draft.value(false, "lobbyFrameRate").getAsInt());
        assertEquals(.15, draft.value(false, "musicVolume").getAsDouble());
        assertTrue(draft.dirty());
    }

    @Test
    void backendRefreshKeepsDirtyInputAndMarksStaleOptions() {
        SettingsDraft draft = new SettingsDraft(snapshot(7, 12, 60));
        draft.edit(true, "renderDistance", new JsonPrimitive(20));
        draft.refresh(snapshot(8, 14, 90));
        assertTrue(draft.stale());
        assertEquals(20, draft.value(true, "renderDistance").getAsInt());
        assertEquals(90, draft.value(false, "lobbyFrameRate").getAsInt());
        draft.cancel();
        assertFalse(draft.stale());
        assertEquals(14, draft.value(true, "renderDistance").getAsInt());
    }

    private static JsonObject snapshot(long revision, int distance, int fps) {
        JsonObject state = new JsonObject();
        state.addProperty("settingsRevision", revision);
        JsonObject options = new JsonObject();
        JsonObject fields = new JsonObject();
        JsonObject renderDistance = new JsonObject();
        renderDistance.addProperty("section", "graphics");
        renderDistance.addProperty("label", "Дальность прорисовки");
        renderDistance.addProperty("kind", "integer");
        renderDistance.addProperty("value", distance);
        renderDistance.addProperty("defaultValue", 12);
        renderDistance.addProperty("available", true);
        renderDistance.addProperty("min", 2);
        renderDistance.addProperty("max", 32);
        fields.add("renderDistance", renderDistance);
        options.add("fields", fields);
        state.add("nativeOptions", options);
        JsonObject lobby = new JsonObject();
        lobby.addProperty("lobbyFrameRate", fps);
        lobby.addProperty("musicVolume", .55);
        state.add("settings", lobby);
        return state;
    }
}
