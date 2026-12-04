package org.luminants.client;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minecraft.client.Minecraft;
import net.minecraft.client.User;

import java.nio.file.Path;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Thread-safe state boundary between native Minecraft/networking and the browser.
 * No opaque backend token or Ely.by access token is ever placed in this state.
 */
final class LobbyRuntime implements AutoCloseable {
    private static final Gson GSON = new Gson();
    private final Object lock = new Object();
    private final LobbySettings settings;
    private final Minecraft minecraft;
    private final MinecraftOptionsService nativeOptions;
    private final TestWorldService testWorld;
    private final FullscreenConfirmation fullscreenConfirmation = new FullscreenConfirmation(System::nanoTime);
    private final RealtimeClient realtime;
    private final User gameIdentity;

    private String phase = "INITIALIZING";
    private String connection = "DISCONNECTED";
    private String errorCode;
    private String errorMessage;
    private String playerId;
    private JsonObject account;
    private JsonObject modes;
    private JsonObject ratings;
    private JsonObject season;
    private JsonObject history;
    private JsonObject leaderboard;
    private JsonObject position;
    private String ratingsStatus = "LOADING";
    private String historyStatus = "LOADING";
    private String leaderboardStatus = "LOADING";
    private int leaderboardPage;
    private String skinModel = "wide";
    private String profileStatus = "LOADING";
    private volatile boolean verified;
    private volatile boolean closed;
    private volatile long updateVersion;
    private long settingsRevision;
    private boolean testWorldPending;
    private String testWorldError;

    LobbyRuntime(Minecraft minecraft) {
        this.minecraft = minecraft;
        Path file = minecraft.gameDirectory.toPath().resolve("config/luminants-ui.json");
        settings = new LobbySettings(file);
        nativeOptions = new MinecraftOptionsService(minecraft);
        testWorld = new TestWorldService(minecraft, this);
        gameIdentity = minecraft.getUser();
        realtime = new RealtimeClient(this, gameIdentity);
    }

    void start() {
        if (gameIdentity == null || gameIdentity.getAccessToken() == null
                || gameIdentity.getAccessToken().isBlank()
                || gameIdentity.getAccessToken().equals("0")
                || gameIdentity.getName() == null || !gameIdentity.getName().matches("[A-Za-z0-9_]{1,16}")
                || gameIdentity.getProfileId() == null) {
            failure("SESSION_EXPIRED", "Откройте Luminants Launcher и войдите в Ely.by заново.");
            return;
        }
        realtime.start();
    }

    float lobbyMusicVolume() {
        return settings.lobbyMusicVolume();
    }

    int lobbyFrameRate() {
        return settings.lobbyFrameRate();
    }

    /** Called by LuminantsScreen on the game thread. Vanilla edits are reflected here. */
    void refreshNativeOptions() {
        if (nativeOptions.refresh()) synchronized (lock) {
            settingsRevision++;
            updateVersion++;
        }
    }

    /** Main-thread-only optimistic concurrency check for preference edits. */
    long settingsRevision() {
        refreshNativeOptions();
        synchronized (lock) { return settingsRevision; }
    }

    boolean fullscreenConfirmationPending() { return fullscreenConfirmation.pending() != null; }

    void tickFullscreenConfirmation() {
        var pending = fullscreenConfirmation.pending();
        if (pending == null) return;
        if (nativeOptions.fullscreenValue() != pending.target() || fullscreenConfirmation.expired()) {
            cancelFullscreenConfirmation();
        }
    }

    boolean finishFullscreenConfirmation(long id, boolean keep) {
        tickFullscreenConfirmation();
        var pending = fullscreenConfirmation.take(id);
        if (pending == null) return false;
        if (keep) {
            nativeOptions.save();
            synchronized (lock) { updateVersion++; }
            return true;
        }
        return restoreFullscreen(pending);
    }

    void cancelFullscreenConfirmation() {
        var pending = fullscreenConfirmation.clear();
        if (pending != null) restoreFullscreen(pending);
    }

    private boolean restoreFullscreen(FullscreenConfirmation.Pending pending) {
        boolean ok = true;
        if (nativeOptions.fullscreenValue() == pending.target()) {
            JsonObject restore = new JsonObject();
            restore.addProperty("fullscreen", pending.previous());
            JsonObject previous = nativeOptions.snapshot();
            ok = nativeOptions.apply(restore);
            if (!previous.equals(nativeOptions.snapshot())) synchronized (lock) { settingsRevision++; }
            if (!ok) System.getLogger(LobbyRuntime.class.getName()).log(System.Logger.Level.WARNING,
                    "Could not restore provisional fullscreen mode");
        } else {
            // An external fullscreen toggle already replaced this trial.
            refreshNativeOptions();
        }
        synchronized (lock) { updateVersion++; }
        return ok;
    }

    void phase(String phase) {
        synchronized (lock) { this.phase = phase; updateVersion++; }
    }

    void connection(String connection) {
        synchronized (lock) {
            this.connection = connection;
            updateVersion++;
        }
    }

    void reconnecting() {
        synchronized (lock) {
            connection = "RECONNECTING";
            // The previous profile is cached for rendering, but it is not an active auth state.
            verified = false;
            updateVersion++;
        }
    }

    void failure(String code, String message) {
        synchronized (lock) {
            phase = "ERROR";
            connection = "ERROR";
            errorCode = code;
            errorMessage = message;
            verified = false;
            updateVersion++;
        }
    }

    void authenticated(String backendPlayerId, String elyUuid, String nickname) {
        if (closed) return;
        UUID expected = gameIdentity.getProfileId();
        UUID actual;
        try {
            actual = UUID.fromString(elyUuid);
        } catch (IllegalArgumentException invalid) {
            failure("AUTHENTICATION_FAILED", "Сервер вернул некорректную идентичность.");
            realtime.abort();
            return;
        }
        if (!expected.equals(actual) || nickname == null || !nickname.equalsIgnoreCase(gameIdentity.getName())) {
            failure("AUTHENTICATION_FAILED", "Профиль Ely.by не совпадает с игровой сессией.");
            realtime.abort();
            return;
        }
        synchronized (lock) {
            this.playerId = backendPlayerId;
            phase = "LOADING_PROFILE";
            connection = "AUTHENTICATING";
            errorCode = null;
            errorMessage = null;
            profileStatus = "LOADING";
            ratingsStatus = "LOADING";
            historyStatus = "LOADING";
            leaderboardStatus = "LOADING";
            verified = false;
            updateVersion++;
        }
        fetchInitialData();
    }

    private void fetchInitialData() {
        String id;
        synchronized (lock) { id = playerId; }
        if (id == null) return;

        realtime.get("/v1/me", true).whenComplete((json, error) -> {
            if (closed || !realtime.isAuthorized()) return;
            if (error != null || json == null) {
                failure("BACKEND_UNAVAILABLE", "Не удалось получить подтверждённый профиль.");
                return;
            }
            String returnedId = jsonString(json, "playerId");
            if (!id.equalsIgnoreCase(returnedId)
                    || !gameIdentity.getName().equalsIgnoreCase(jsonString(json, "nickname"))
                    || !"ACTIVE".equals(jsonString(json, "accountStatus"))) {
                failure("ACCOUNT_RESTRICTED", "Профиль ограничен или не совпадает с Ely.by.");
                return;
            }
            synchronized (lock) {
                if (closed || !realtime.isAuthorized()) return;
                account = json.deepCopy();
                profileStatus = "READY";
                verified = true;
                phase = "READY";
                connection = "CONNECTED";
                errorCode = null;
                errorMessage = null;
                updateVersion++;
            }
            refreshPublicData();
        });
    }

    private void refreshPublicData() {
        String id;
        synchronized (lock) { id = playerId; }
        if (id == null || !verified) return;
        realtime.get("/v1/modes", false).whenComplete((json, error) -> {
            if (error == null && json != null) synchronized (lock) { modes = json.deepCopy(); updateVersion++; }
        });
        realtime.get("/v1/seasons/current", false).whenComplete((json, error) -> {
            if (error == null && json != null) synchronized (lock) { season = json.deepCopy(); updateVersion++; }
        });
        realtime.get("/v1/players/" + id + "/ratings", false).whenComplete((json, error) -> {
            synchronized (lock) {
                ratings = error == null && json != null ? json.deepCopy() : null;
                ratingsStatus = error == null && json != null ? "READY" : "ERROR";
                updateVersion++;
            }
        });
        refreshModeData();
    }

    void refreshModeData() {
        String id;
        String mode = settings.mode();
        int offset;
        synchronized (lock) {
            if (!verified || playerId == null) return;
            id = playerId;
            offset = leaderboardPage * 30;
            historyStatus = "LOADING";
            leaderboardStatus = "LOADING";
            history = null;
            leaderboard = null;
            position = null;
            updateVersion++;
        }
        realtime.get("/v1/players/" + id + "/matches?mode=" + mode + "&limit=30&offset=0", false)
                .whenComplete((json, error) -> {
                    if (!settings.mode().equals(mode)) return;
                    synchronized (lock) {
                        history = error == null && json != null ? json.deepCopy() : null;
                        historyStatus = error != null || json == null ? "ERROR" :
                                isEmpty(json, "items") ? "EMPTY" : "READY";
                        updateVersion++;
                    }
                });
        realtime.get("/v1/leaderboards/" + mode + "?limit=30&offset=" + offset, false)
                .whenComplete((json, error) -> {
                    synchronized (lock) {
                        if (!settings.mode().equals(mode) || leaderboardPage * 30 != offset) return;
                    }
                    synchronized (lock) {
                        leaderboard = error == null && json != null ? json.deepCopy() : null;
                        leaderboardStatus = error != null || json == null ? "ERROR" :
                                isEmpty(json, "items") ? "EMPTY" : "READY";
                        updateVersion++;
                    }
                });
        realtime.get("/v1/leaderboards/" + mode + "/players/" + id + "/position", false)
                .whenComplete((json, error) -> {
                    if (!settings.mode().equals(mode)) return;
                    synchronized (lock) { position = error == null && json != null ? json.deepCopy() : null; updateVersion++; }
                });
    }

    void updateCountry(String countryCode) {
        if (countryCode == null || !countryCode.matches("[A-Z]{2}") || !verified) return;
        JsonObject body = new JsonObject();
        body.addProperty("countryCode", countryCode);
        realtime.patch("/v1/me/preferences", body).whenComplete((json, err) -> {
            if (err != null || json == null) {
                panelError("Не удалось обновить флаг. Повторите попытку.");
                return;
            }
            synchronized (lock) { account = json.deepCopy(); updateVersion++; }
        });
    }

    void panelError(String message) {
        synchronized (lock) { errorMessage = message; updateVersion++; }
    }

    boolean reserveTestWorld() {
        return !closed && testWorld.reserve();
    }

    boolean canStartTestWorld() {
        synchronized (lock) {
            return testWorldAuthorized(closed, verified, realtime.isAuthorized(), phase, connection,
                    profileStatus, jsonString(account, "nickname"));
        }
    }

    static boolean testWorldAuthorized(boolean closed, boolean verified, boolean socketAuthorized,
                                       String phase, String connection, String profileStatus, String nickname) {
        return !closed && verified && socketAuthorized && "READY".equals(phase) && "CONNECTED".equals(connection)
                && "READY".equals(profileStatus) && nickname != null && !nickname.isBlank();
    }

    void acknowledgeTestWorld() { testWorld.acknowledge(); }
    void cancelTestWorld() { testWorld.cancel(); }
    void tickTestWorld() { if (!closed) testWorld.tick(); }

    void testWorldState(boolean pending, String error) {
        synchronized (lock) {
            testWorldPending = pending;
            testWorldError = error;
            updateVersion++;
        }
    }

    void skinModel(String nickname, String model) {
        if (!"slim".equals(model) && !"wide".equals(model)) return;
        synchronized (lock) {
            if (!verified || account == null
                    || !nickname.equalsIgnoreCase(jsonString(account, "nickname"))) return;
            if (skinModel.equals(model)) return;
            skinModel = model;
            updateVersion++;
        }
    }

    long version() { return updateVersion; }

    String loadingErrorMessage() {
        synchronized (lock) { return errorMessage; }
    }

    /** Called on the Minecraft thread. Network callbacks never grant access to game actions. */
    CompletableFuture<Boolean> action(JsonObject request) {
        if (closed || request == null || !request.has("type")) return CompletableFuture.completedFuture(false);
        try {
            String type = request.get("type").getAsString();
            switch (type) {
                case "retry" -> { realtime.retry(); return CompletableFuture.completedFuture(true); }
                case "setMode" -> {
                    String mode = jsonString(request, "mode");
                    if (!LobbySettings.MODES.contains(mode)) return CompletableFuture.completedFuture(false);
                    settings.setMode(mode);
                    synchronized (lock) { leaderboardPage = 0; }
                    if (verified) refreshModeData();
                    synchronized (lock) { updateVersion++; }
                    return CompletableFuture.completedFuture(true);
                }
                case "setLeaderboardPage" -> {
                    if (!request.has("page")) return CompletableFuture.completedFuture(false);
                    int page = request.get("page").getAsInt();
                    if (page < 0 || page > 1000) return CompletableFuture.completedFuture(false);
                    synchronized (lock) { leaderboardPage = page; }
                    if (verified) refreshModeData();
                    synchronized (lock) { updateVersion++; }
                    return CompletableFuture.completedFuture(true);
                }
                case "refresh" -> {
                    if (verified) refreshPublicData();
                    return CompletableFuture.completedFuture(true);
                }
                case "setCountry" -> {
                    String country = jsonString(request, "countryCode");
                    if (!verified || !country.matches("[A-Z]{2}")) return CompletableFuture.completedFuture(false);
                    updateCountry(country);
                    return CompletableFuture.completedFuture(true);
                }
                case "applyOptions" -> {
                    if (fullscreenConfirmationPending()) return CompletableFuture.completedFuture(false);
                    JsonObject nativeChanges = request.has("native") && request.get("native").isJsonObject()
                            ? request.getAsJsonObject("native").deepCopy() : null;
                    JsonObject lobbyChanges = request.has("lobby") && request.get("lobby").isJsonObject()
                            ? request.getAsJsonObject("lobby").deepCopy() : null;
                    if (nativeChanges == null || lobbyChanges == null
                            || !settings.validateBatch(lobbyChanges) || !nativeOptions.validate(nativeChanges))
                        return CompletableFuture.completedFuture(false);
                    JsonObject previousNative = nativeOptions.snapshot();
                    JsonObject previousLobby = settings.asJson();
                    boolean beforeFullscreen = nativeOptions.fullscreenValue();
                    boolean provisional = nativeChanges.has("fullscreen")
                            && nativeChanges.get("fullscreen").getAsBoolean() != beforeFullscreen;
                    boolean ok = nativeOptions.apply(nativeChanges, provisional) && settings.applyBatch(lobbyChanges);
                    boolean fullscreenChanged = nativeOptions.fullscreenValue() != beforeFullscreen;
                    if (fullscreenChanged) {
                        fullscreenConfirmation.start(beforeFullscreen, nativeOptions.fullscreenValue());
                        if (!ok) cancelFullscreenConfirmation();
                    }
                    if (!previousNative.equals(nativeOptions.snapshot()) || !previousLobby.equals(settings.asJson())) {
                        synchronized (lock) {
                            settingsRevision++;
                            updateVersion++;
                        }
                    }
                    return CompletableFuture.completedFuture(ok);
                }
                case "exit", "openLauncher" -> {
                    minecraft.execute(() -> LuminantsClient.handleUiNavigation(type));
                    return CompletableFuture.completedFuture(true);
                }
                default -> { return CompletableFuture.completedFuture(false); }
            }
        } catch (RuntimeException invalid) {
            return CompletableFuture.completedFuture(false);
        }
    }

    JsonObject snapshot() {
        JsonObject output = new JsonObject();
        synchronized (lock) {
            output.addProperty("phase", phase);
            output.addProperty("connection", connection);
            output.addProperty("authenticated", verified && "CONNECTED".equals(connection));
            output.addProperty("backendAvailable", verified && "CONNECTED".equals(connection));
            output.addProperty("version", updateVersion);
            output.addProperty("settingsRevision", settingsRevision);
            output.addProperty("testWorldPending", testWorldPending);
            output.addProperty("testWorldError", testWorldError);
            var confirmation = fullscreenConfirmation.pending();
            output.add("fullscreenConfirmation", confirmation == null ? null : confirmation.asJson());
            if (errorCode != null || errorMessage != null) {
                JsonObject error = new JsonObject();
                if (errorCode != null) error.addProperty("code", errorCode);
                if (errorMessage != null) error.addProperty("message", errorMessage);
                output.add("error", error);
            }
            output.add("account", copyOrNull(account));
            output.add("profile", copyOrNull(account));
            output.add("modes", copyOrNull(modes));
            output.add("ratings", copyOrNull(ratings));
            output.add("season", copyOrNull(season));
            output.add("history", copyOrNull(history));
            output.add("leaderboard", copyOrNull(leaderboard));
            output.add("position", copyOrNull(position));
            output.addProperty("profileStatus", profileStatus);
            output.addProperty("ratingsStatus", ratingsStatus);
            output.addProperty("historyStatus", historyStatus);
            output.addProperty("leaderboardStatus", leaderboardStatus);
            output.addProperty("leaderboardPage", leaderboardPage);
            output.addProperty("skinUrl", verified ? "/api/skin" : "");
            output.addProperty("skinModel", skinModel);
            JsonElement selectedRating = null;
            if (ratings != null && ratings.has("items") && ratings.get("items").isJsonArray()) {
                for (JsonElement item : ratings.getAsJsonArray("items")) {
                    if (item.isJsonObject() && settings.mode().equals(jsonString(item.getAsJsonObject(), "modeId"))) {
                        selectedRating = item.deepCopy();
                        break;
                    }
                }
            }
            output.add("currentRating", selectedRating);
        }
        output.addProperty("selectedMode", settings.mode());
        output.add("settings", settings.asJson());
        output.add("nativeOptions", nativeOptions.snapshot());
        return output;
    }

    void resumed(String id) {
        // Resume authenticates the internal player ID via a previously
        // verified server-issued session. Ely.by UUID was checked before the
        // client accepted that session token; only the same player may resume.
        synchronized (lock) {
            if (!verified && (playerId == null || !playerId.equalsIgnoreCase(id))) {
                failure("AUTHENTICATION_FAILED", "Сессия Luminants не соответствует игроку.");
                realtime.abort();
                return;
            }
        }
        authenticated(id, gameIdentity.getProfileId().toString(), gameIdentity.getName());
    }

    static String jsonString(JsonObject json, String key) {
        if (json == null || !json.has(key) || json.get(key).isJsonNull()) return "";
        try { return json.get(key).getAsString(); }
        catch (RuntimeException invalid) { return ""; }
    }

    static JsonElement copyOrNull(JsonObject json) {
        return json == null ? com.google.gson.JsonNull.INSTANCE : json.deepCopy();
    }

    private static boolean isEmpty(JsonObject json, String key) {
        return json.has(key) && json.get(key).isJsonArray() && json.getAsJsonArray(key).isEmpty();
    }

    @Override
    public void close() {
        closed = true;
        realtime.close();
    }
}
