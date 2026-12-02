package org.luminants.client;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Set;

/** Local presentation preferences only. Never persists a game or backend session. */
final class LobbySettings {
    static final Set<String> MODES = Set.of("vanilla_end_game", "sumo", "boxing", "uhc", "pot_nodebuff");
    private static final Set<String> TABS = Set.of("PLAY", "PROFILE", "LEADERBOARD", "SETTINGS", "HISTORY");
    private final Path file;
    private final Gson gson = new Gson();

    private String selectedMode = "vanilla_end_game";
    private String selectedTab = "PLAY";
    private double musicVolume = 0.55;
    private double uiVolume = 0.7;
    private boolean musicEnabled = true;
    private boolean reducedMotion = false;
    private String effectsQuality = "MEDIUM";

    LobbySettings(Path file) {
        this.file = file;
        try {
            if (!Files.isRegularFile(file) || Files.size(file) > 8192) return;
            JsonObject json = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
            selectedMode = validMode(readString(json, "selectedMode", selectedMode));
            selectedTab = validTab(readString(json, "selectedTab", selectedTab));
            musicVolume = clamp(readDouble(json, "musicVolume", musicVolume));
            uiVolume = clamp(readDouble(json, "uiVolume", uiVolume));
            musicEnabled = readBoolean(json, "musicEnabled", musicEnabled);
            reducedMotion = readBoolean(json, "reducedMotion", reducedMotion);
            effectsQuality = validQuality(readString(json, "effectsQuality", effectsQuality));
        } catch (IOException | RuntimeException ignored) {
            // Corrupt optional settings never prevent Ely.by session verification.
        }
    }

    synchronized String mode() { return selectedMode; }
    synchronized String tab() { return selectedTab; }
    synchronized float lobbyMusicVolume() { return musicEnabled ? (float) musicVolume : 0.0F; }

    synchronized void setMode(String mode) {
        if (!MODES.contains(mode)) return;
        selectedMode = mode;
        save();
    }

    synchronized void setTab(String tab) {
        if (!TABS.contains(tab)) return;
        selectedTab = tab;
        save();
    }

    synchronized boolean set(String key, JsonObject body) {
        if (!body.has("value") || body.get("value").isJsonNull()) return false;
        try {
            switch (key) {
                case "musicVolume" -> musicVolume = clamp(body.get("value").getAsDouble());
                case "uiVolume" -> uiVolume = clamp(body.get("value").getAsDouble());
                case "musicEnabled" -> musicEnabled = body.get("value").getAsBoolean();
                case "reducedMotion" -> reducedMotion = body.get("value").getAsBoolean();
                case "effectsQuality" -> {
                    String quality = body.get("value").getAsString();
                    if (!Set.of("LOW", "MEDIUM", "HIGH").contains(quality)) return false;
                    effectsQuality = quality;
                }
                default -> { return false; }
            }
        } catch (RuntimeException badValue) {
            return false;
        }
        save();
        return true;
    }

    synchronized JsonObject asJson() {
        JsonObject json = new JsonObject();
        json.addProperty("selectedMode", selectedMode);
        json.addProperty("selectedTab", selectedTab);
        json.addProperty("musicVolume", musicVolume);
        json.addProperty("uiVolume", uiVolume);
        json.addProperty("musicEnabled", musicEnabled);
        json.addProperty("reducedMotion", reducedMotion);
        json.addProperty("effectsQuality", effectsQuality);
        return json;
    }

    private void save() {
        try {
            Files.createDirectories(file.getParent());
            Path temp = Files.createTempFile(file.getParent(), "luminants-ui-", ".tmp");
            try {
                Files.writeString(temp, gson.toJson(asJson()), StandardCharsets.UTF_8);
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(temp);
            }
        } catch (IOException ignored) {
            // An unwritable configuration folder affects preferences, never identity.
        }
    }

    private static String readString(JsonObject object, String key, String fallback) {
        return object.has(key) && !object.get(key).isJsonNull() ? object.get(key).getAsString() : fallback;
    }

    private static double readDouble(JsonObject object, String key, double fallback) {
        return object.has(key) && !object.get(key).isJsonNull() ? object.get(key).getAsDouble() : fallback;
    }

    private static boolean readBoolean(JsonObject object, String key, boolean fallback) {
        return object.has(key) && !object.get(key).isJsonNull() ? object.get(key).getAsBoolean() : fallback;
    }

    private static double clamp(double value) {
        if (!Double.isFinite(value)) return 0.5;
        return Math.max(0, Math.min(1, value));
    }

    private static String validMode(String mode) { return MODES.contains(mode) ? mode : "vanilla_end_game"; }
    private static String validTab(String tab) { return TABS.contains(tab) ? tab : "PLAY"; }
    private static String validQuality(String quality) { return Set.of("LOW", "MEDIUM", "HIGH").contains(quality) ? quality : "MEDIUM"; }
}
