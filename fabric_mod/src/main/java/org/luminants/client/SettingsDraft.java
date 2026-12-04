package org.luminants.client;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.util.Map;
import java.util.Set;

/**
 * Main-thread owned settings transaction. Values edited by a widget are kept
 * separate from Minecraft's Options and from persisted Luminants preferences.
 * Refreshes may update the confirmed baseline but never discard dirty input.
 */
final class SettingsDraft {
    enum Category { GENERAL, CONTROLS, GRAPHICS, AUDIO }

    private static final Map<String, JsonElement> LOBBY_DEFAULTS = Map.of(
            "reducedMotion", new JsonPrimitive(false),
            "musicVolume", new JsonPrimitive(.55),
            "uiVolume", new JsonPrimitive(.7),
            "musicEnabled", new JsonPrimitive(true),
            "effectsQuality", new JsonPrimitive("MEDIUM"),
            "lobbyFrameRate", new JsonPrimitive(60),
            "videoEnabled", new JsonPrimitive(true),
            "skinAnimationEnabled", new JsonPrimitive(true)
    );

    private final JsonObject metadata = new JsonObject();
    private final JsonObject confirmedNative = new JsonObject();
    private final JsonObject confirmedLobby = new JsonObject();
    private final JsonObject draftNative = new JsonObject();
    private final JsonObject draftLobby = new JsonObject();
    private long revision;
    private boolean stale;

    SettingsDraft(JsonObject source) {
        refresh(source);
    }

    long revision() { return revision; }
    boolean stale() { return stale; }
    boolean dirty() { return !nativeChanges().isEmpty() || !lobbyChanges().isEmpty(); }
    boolean changesFullscreen() { return nativeChanges().has("fullscreen"); }
    JsonObject fields() { return metadata.deepCopy(); }

    JsonElement value(boolean nativeSetting, String key) {
        return (nativeSetting ? draftNative : draftLobby).get(key);
    }

    void edit(boolean nativeSetting, String key, JsonElement value) {
        if (key == null || value == null || !value.isJsonPrimitive()) return;
        if (nativeSetting && !metadata.has(key)) return;
        if (!nativeSetting && !LOBBY_DEFAULTS.containsKey(key)) return;
        (nativeSetting ? draftNative : draftLobby).add(key, value.deepCopy());
    }

    void refresh(JsonObject source) {
        if (source == null) return;
        long nextRevision = source.has("settingsRevision") ? source.get("settingsRevision").getAsLong() : revision;
        boolean hadEdits = dirty();
        if (nextRevision != revision && hadEdits) stale = true;
        JsonObject newFields = obj(obj(source, "nativeOptions"), "fields");
        JsonObject newLobby = obj(source, "settings");
        if (newFields != null) {
            for (Map.Entry<String, JsonElement> entry : newFields.entrySet()) {
                if (!entry.getValue().isJsonObject()) continue;
                JsonObject field = entry.getValue().getAsJsonObject();
                if (!field.has("value")) continue;
                String key = entry.getKey();
                JsonElement old = confirmedNative.get(key);
                boolean modified = old != null && !old.equals(draftNative.get(key));
                confirmedNative.add(key, field.get("value").deepCopy());
                if (!modified) draftNative.add(key, field.get("value").deepCopy());
                metadata.add(key, field.deepCopy());
            }
        }
        if (newLobby != null) {
            for (var entry : LOBBY_DEFAULTS.entrySet()) {
                String key = entry.getKey();
                JsonElement next = newLobby.has(key) ? newLobby.get(key) : entry.getValue();
                JsonElement old = confirmedLobby.get(key);
                boolean modified = old != null && !old.equals(draftLobby.get(key));
                confirmedLobby.add(key, next.deepCopy());
                if (!modified) draftLobby.add(key, next.deepCopy());
            }
        }
        revision = nextRevision;
    }

    JsonObject nativeChanges() { return changed(confirmedNative, draftNative); }
    JsonObject lobbyChanges() { return changed(confirmedLobby, draftLobby); }

    void cancel() {
        draftNative.asMap().clear();
        draftLobby.asMap().clear();
        confirmedNative.entrySet().forEach(e -> draftNative.add(e.getKey(), e.getValue().deepCopy()));
        confirmedLobby.entrySet().forEach(e -> draftLobby.add(e.getKey(), e.getValue().deepCopy()));
        stale = false;
    }

    void reset(Category category) {
        Set<String> sections = switch (category) {
            case CONTROLS -> Set.of("controls");
            case GRAPHICS -> Set.of("display", "graphics");
            case AUDIO -> Set.of("sound");
            default -> Set.of();
        };
        for (var entry : metadata.entrySet()) {
            JsonObject field = entry.getValue().getAsJsonObject();
            if (!field.has("defaultValue") || !sections.contains(str(field, "section"))) continue;
            if (field.has("available") && !field.get("available").getAsBoolean()) continue;
            JsonElement value = field.get("defaultValue");
            if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()
                    && field.has("min") && field.has("max")) {
                double defaultNumber = value.getAsDouble();
                double min = field.get("min").getAsDouble();
                double max = field.get("max").getAsDouble();
                if (Double.isFinite(defaultNumber)) {
                    double clamped = Math.clamp(defaultNumber, min, max);
                    value = "integer".equals(str(field, "kind"))
                            ? new JsonPrimitive((int) clamped) : new JsonPrimitive(clamped);
                }
            }
            edit(true, entry.getKey(), value);
        }
        Set<String> keys = switch (category) {
            case GENERAL -> Set.of("reducedMotion");
            case GRAPHICS -> Set.of("effectsQuality", "lobbyFrameRate", "videoEnabled", "skinAnimationEnabled");
            case AUDIO -> Set.of("musicEnabled", "musicVolume", "uiVolume");
            default -> Set.of();
        };
        for (String key : keys) edit(false, key, LOBBY_DEFAULTS.get(key));
    }

    boolean apply(LobbyRuntime runtime) {
        if (!dirty()) return true;
        if (stale || runtime.settingsRevision() != revision) {
            stale = true;
            return false;
        }
        boolean result = runtime.applySettings(nativeChanges(), lobbyChanges(), revision);
        if (result) {
            stale = false;
            refresh(runtime.snapshot());
            cancel();
        }
        return result;
    }

    private static JsonObject changed(JsonObject source, JsonObject edited) {
        JsonObject result = new JsonObject();
        for (var e : edited.entrySet()) {
            JsonElement old = source.get(e.getKey());
            if (old != null && !old.equals(e.getValue())) result.add(e.getKey(), e.getValue().deepCopy());
        }
        return result;
    }

    private static JsonObject obj(JsonObject object, String key) {
        return object != null && object.has(key) && object.get(key).isJsonObject()
                ? object.getAsJsonObject(key) : null;
    }

    private static String str(JsonObject object, String key) {
        return object.has(key) && !object.get(key).isJsonNull() ? object.get(key).getAsString() : "";
    }
}
