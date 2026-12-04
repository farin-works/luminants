package org.luminants.client;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonNull;
import net.minecraft.client.Minecraft;
import org.cef.CefClient;
import org.cef.browser.CefBrowser;
import org.cef.browser.CefFrame;
import org.cef.browser.CefMessageRouter;
import org.cef.callback.CefQueryCallback;
import org.cef.handler.CefMessageRouterHandlerAdapter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Scoped JCEF message router for the Luminants document only.
 * Browser messages contain an allowlisted command and bounded JSON arguments.
 * They never contain an Ely.by credential or expose arbitrary Java methods.
 */
final class NativeUiBridge implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(NativeUiBridge.class);
    private static final int MAX_QUERY_LENGTH = 16 * 1024;
    private static final int MAX_PENDING = 64;
    private static final Set<String> COMMANDS = Set.of(
            "state.get", "performance.get", "settings.get", "settings.apply",
            "settings.confirmFullscreen", "settings.revertFullscreen",
            "lobby.setMode", "lobby.setLeaderboardPage", "lobby.startTestWorld", "profile.setCountry",
            "profile.refresh", "backend.retry", "game.exit", "launcher.open"
    );

    private volatile CefBrowser browser;
    private final CefClient client;
    private final CefMessageRouter router;
    private final RouterHandler handler = new RouterHandler();
    private final LobbyRuntime runtime;
    private final LobbyPerformance performance;
    private final URI trustedOrigin;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean initialSnapshotReceived = new AtomicBoolean();
    private final AtomicBoolean untrustedRequestReported = new AtomicBoolean();
    private final AtomicBoolean queryReceived = new AtomicBoolean();
    private final ConcurrentHashMap<Long, CompletableFuture<?>> pending = new ConcurrentHashMap<>();
    private long sentVersion = -1;
    private long lastPerformanceEvent;
    private JsonObject lastState;

    NativeUiBridge(CefClient client, LocalUiServer resources, LobbyRuntime runtime, LobbyPerformance performance) {
        this.client = client;
        this.runtime = runtime;
        this.performance = performance;
        this.trustedOrigin = URI.create(resources.url());
        CefMessageRouter created = CefMessageRouter.create(
                new CefMessageRouter.CefMessageRouterConfig("luminantsQuery", "luminantsCancelQuery"));
        if (!created.addHandler(handler, true)) {
            created.dispose();
            throw new IllegalStateException("Cannot register Luminants IPC handler");
        }
        try {
            client.addMessageRouter(created);
        } catch (RuntimeException | LinkageError failed) {
            created.removeHandler(handler);
            created.dispose();
            throw failed;
        }
        router = created;
    }

    /** Bind the owned browser before its blank page navigates to the UI. */
    void attachBrowser(CefBrowser owned) {
        if (closed.get() || browser != null || owned == null || owned.getClient() != client)
            throw new IllegalStateException("Cannot bind Luminants IPC to this browser");
        browser = owned;
    }

    boolean initialSnapshotReceived() { return initialSnapshotReceived.get(); }

    String handshakeDiagnostic() {
        if (!queryReceived.get()) return "NO_QUERY";
        return untrustedRequestReported.get() ? "UNTRUSTED_CONTEXT" : "NO_STATE_RESPONSE";
    }

    /** Called on the Minecraft client thread; no synchronous JCEF request waits. */
    void tick() {
        // Event listeners are installed during React mounting; the first cefQuery
        // is the main-frame handshake. Never drop the first event on about:blank.
        if (closed.get() || browser == null || !initialSnapshotReceived.get()) return;
        long version = runtime.version();
        if (sentVersion != version) {
            JsonObject next = runtime.snapshot();
            JsonObject event = stateEvent(lastState, next);
            if (emit("state", event)) {
                lastState = next;
                sentVersion = event.get("version").getAsLong();
            }
        }
        long now = System.nanoTime();
        if (now - lastPerformanceEvent >= 1_000_000_000L) {
            JsonObject telemetry = performance.snapshot();
            // A revision heartbeat lets React recover a missed state patch
            // without continuously polling the complete Minecraft snapshot.
            telemetry.addProperty("stateVersion", runtime.version());
            if (emit("performance", telemetry)) lastPerformanceEvent = now;
        }
    }

    static JsonObject stateEvent(JsonObject previous, JsonObject next) {
        JsonObject changes = new JsonObject();
        for (var field : next.entrySet()) {
            if (previous == null || !field.getValue().equals(previous.get(field.getKey())))
                changes.add(field.getKey(), field.getValue().deepCopy());
        }
        if (previous != null) for (var field : previous.entrySet()) {
            if (!next.has(field.getKey())) changes.add(field.getKey(), JsonNull.INSTANCE);
        }
        JsonObject event = new JsonObject();
        // Network callbacks can advance the runtime revision between tick's
        // cheap version check and snapshot(). Label the actual snapshot.
        event.addProperty("version", next.get("version").getAsLong());
        event.add("changes", changes);
        return event;
    }

    private JsonObject snapshot() {
        JsonObject state = runtime.snapshot();
        state.add("performance", performance.snapshot());
        state.addProperty("windowActive", performance.windowActive());
        return state;
    }

    /** The native ID is stable even when JCEF supplies a different Java wrapper. */
    private boolean ownedBrowser(CefBrowser candidate) {
        CefBrowser current = browser;
        return !closed.get() && candidate != null && current != null
                && candidate.getClient() == client && current.getIdentifier() > 0
                && candidate.getIdentifier() == current.getIdentifier();
    }

    /** Only the exact main document of the browser created by this screen may call Java. */
    boolean trusted(CefBrowser caller, CefFrame frame) {
        if (!ownedBrowser(caller) || frame == null || !frame.isValid() || !frame.isMain()) return false;
        return trustedDocument(frame.getURL(), trustedOrigin) && trustedDocument(caller.getURL(), trustedOrigin);
    }

    static boolean trustedDocument(String url, URI trustedOrigin) {
        if (url == null) return false;
        try {
            URI parsed = URI.create(url);
            String path = parsed.getRawPath();
            return "http".equals(parsed.getScheme())
                    && trustedOrigin.getHost().equals(parsed.getHost())
                    && parsed.getPort() == trustedOrigin.getPort()
                    && parsed.getRawUserInfo() == null && parsed.getRawFragment() == null
                    && ("/".equals(path) || "/index.html".equals(path))
                    && (parsed.getRawQuery() == null || "perf=1".equals(parsed.getRawQuery()));
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    static boolean allowedCommand(String command) { return COMMANDS.contains(command); }

    private boolean emit(String kind, JsonObject payload) {
        if (closed.get() || browser == null) return false;
        try {
            CefFrame frame = browser.getMainFrame();
            if (!trusted(browser, frame)) return false;
            JsonObject event = new JsonObject();
            event.addProperty("kind", kind);
            event.add("payload", payload);
            // Gson escapes script-sensitive text, including arbitrary account display names.
            frame.executeJavaScript(
                    "window.dispatchEvent(new CustomEvent('luminants:native', {detail:"
                            + event + "}));", frame.getURL(), 0);
            return true;
        } catch (RuntimeException | LinkageError interrupted) {
            // Chromium may have destroyed its document between trust checking and dispatch.
            // A closed browser must never crash the Minecraft render thread.
            return false;
        }
    }

    private static JsonObject success(JsonObject result) {
        JsonObject response = new JsonObject();
        response.addProperty("ok", true);
        response.add("data", result);
        return response;
    }

    private static JsonObject error(String code, String message) {
        JsonObject response = new JsonObject();
        response.addProperty("ok", false);
        JsonObject problem = new JsonObject();
        problem.addProperty("code", code);
        problem.addProperty("message", message);
        response.add("error", problem);
        return response;
    }

    private CompletableFuture<JsonObject> dispatch(String command, JsonObject args) {
        runtime.tickFullscreenConfirmation();
        if ("state.get".equals(command) || "settings.get".equals(command)) {
            runtime.refreshNativeOptions();
            return CompletableFuture.completedFuture(success(snapshot()));
        }
        if ("performance.get".equals(command)) {
            return CompletableFuture.completedFuture(success(performance.snapshot()));
        }
        if ("lobby.startTestWorld".equals(command)) {
            if (!noTestWorldArgs(args)) return CompletableFuture.completedFuture(error("VALIDATION_ERROR", "Команда не принимает параметры."));
            if (!runtime.reserveTestWorld()) return CompletableFuture.completedFuture(error("TEST_WORLD_UNAVAILABLE", "Сейчас нельзя создать тестовый мир."));
            try {
                return CompletableFuture.completedFuture(success(snapshot()));
            } catch (RuntimeException | LinkageError failure) {
                runtime.cancelTestWorld();
                throw failure;
            }
        }

        JsonObject action = new JsonObject();
        switch (command) {
            case "settings.apply" -> {
                if (runtime.fullscreenConfirmationPending())
                    return CompletableFuture.completedFuture(error("FULLSCREEN_CONFIRMATION_PENDING", "Сначала подтвердите режим экрана."));
                long actual = runtime.settingsRevision();
                if (args.has("expectedRevision")) {
                    Long expected = parseSettingsRevision(args.get("expectedRevision"));
                    if (expected == null)
                        return CompletableFuture.completedFuture(error("VALIDATION_ERROR", "Некорректная ревизия настроек."));
                    if (expected != actual)
                        return CompletableFuture.completedFuture(error("STALE_SETTINGS", "Настройки изменились. Обновите значения перед применением."));
                }
                action.addProperty("type", "applyOptions");
                if (args.has("native")) action.add("native", args.get("native").deepCopy());
                if (args.has("lobby")) action.add("lobby", args.get("lobby").deepCopy());
            }
            case "settings.confirmFullscreen", "settings.revertFullscreen" -> {
                Long id = parseSettingsRevision(args.get("id"));
                boolean ok = id != null && runtime.finishFullscreenConfirmation(id, "settings.confirmFullscreen".equals(command));
                return CompletableFuture.completedFuture(ok ? success(snapshot())
                        : error("STALE_FULLSCREEN_CONFIRMATION", "Режим экрана уже изменился или истекло время подтверждения."));
            }
            case "lobby.setMode" -> {
                action.addProperty("type", "setMode");
                if (args.has("mode")) action.add("mode", args.get("mode").deepCopy());
            }
            case "lobby.setLeaderboardPage" -> {
                action.addProperty("type", "setLeaderboardPage");
                if (args.has("page")) action.add("page", args.get("page").deepCopy());
            }
            case "profile.setCountry" -> {
                action.addProperty("type", "setCountry");
                if (args.has("countryCode")) action.add("countryCode", args.get("countryCode").deepCopy());
            }
            case "profile.refresh" -> action.addProperty("type", "refresh");
            case "backend.retry" -> action.addProperty("type", "retry");
            case "game.exit" -> action.addProperty("type", "exit");
            case "launcher.open" -> action.addProperty("type", "openLauncher");
            default -> { return CompletableFuture.completedFuture(error("UNKNOWN_COMMAND", "Неизвестная команда интерфейса.")); }
        }
        return runtime.action(action).thenApply(applied -> applied
                ? success(snapshot())
                : error("VALIDATION_ERROR", "Команда отклонена. Проверьте параметры."));
    }

    static Long parseSettingsRevision(com.google.gson.JsonElement value) {
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) return null;
        try {
            long revision = value.getAsBigDecimal().longValueExact();
            return revision >= 0 ? revision : null;
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    static boolean noTestWorldArgs(JsonObject args) { return args != null && args.isEmpty(); }

    private final class RouterHandler extends CefMessageRouterHandlerAdapter {
        @Override
        public boolean onQuery(CefBrowser caller, CefFrame frame, long id, String request,
                               boolean persistent, CefQueryCallback callback) {
            // MCEF may share CefClient with other browsers. Leave their queries untouched.
            if (!ownedBrowser(caller)) return false;
            queryReceived.set(true);
            if (!trusted(caller, frame)) {
                if (untrustedRequestReported.compareAndSet(false, true))
                    LOGGER.warn("Rejected native UI query from an untrusted document");
                callback.failure(403, "UNTRUSTED_CONTEXT");
                return true;
            }
            // A CefFrame callback wrapper belongs to the CEF thread. Use its
            // stable identifier when rechecking on Minecraft's thread instead.
            String sourceFrameId;
            try {
                sourceFrameId = frame.getIdentifier();
                if (sourceFrameId == null || sourceFrameId.isBlank()) {
                    callback.failure(403, "UNTRUSTED_CONTEXT");
                    return true;
                }
            } catch (RuntimeException | LinkageError invalidFrame) {
                return true; // Chromium has already disposed the source frame.
            }
            if (persistent || request == null || request.length() > MAX_QUERY_LENGTH) {
                callback.success(error("INVALID_REQUEST", "Недопустимый размер запроса.").toString());
                return true;
            }
            JsonObject payload;
            String command;
            JsonObject args;
            try {
                payload = JsonParser.parseString(request).getAsJsonObject();
                command = payload.get("command").getAsString();
                args = payload.has("args") ? payload.getAsJsonObject("args") : new JsonObject();
                if ("lobby.startTestWorld".equals(command) && (!payload.get("command").isJsonPrimitive()
                        || !payload.getAsJsonPrimitive("command").isString() || payload.keySet().stream()
                        .anyMatch(key -> !"command".equals(key) && !"args".equals(key))))
                    throw new IllegalArgumentException("Unexpected test world request field");
            } catch (RuntimeException invalid) {
                callback.success(error("INVALID_REQUEST", "Некорректный формат команды.").toString());
                return true;
            }
            if (!COMMANDS.contains(command)) {
                callback.success(error("UNKNOWN_COMMAND", "Неизвестная команда интерфейса.").toString());
                return true;
            }
            if (pending.size() >= MAX_PENDING) {
                callback.success(error("BUSY", "Слишком много параллельных запросов.").toString());
                return true;
            }
            CompletableFuture<JsonObject> response = new CompletableFuture<>();
            if (pending.putIfAbsent(id, response) != null) {
                callback.success(error("DUPLICATE_REQUEST", "Повторный идентификатор запроса.").toString());
                return true;
            }
            response.whenComplete((result, failure) -> {
                pending.remove(id, response);
                boolean acceptedTestWorld = failure == null && "lobby.startTestWorld".equals(command)
                        && result.get("ok").getAsBoolean();
                if (closed.get() || response.isCancelled()) {
                    if (acceptedTestWorld) runtime.cancelTestWorld();
                    return;
                }
                try {
                    callback.success(failure == null ? result.toString()
                            : error("NATIVE_ERROR", "Нативная операция не выполнена.").toString());
                    if (acceptedTestWorld) runtime.acknowledgeTestWorld();
                    if (failure == null && "state.get".equals(command) && result.get("ok").getAsBoolean()
                            && initialSnapshotReceived.compareAndSet(false, true))
                        LOGGER.info("Native UI initial state IPC handshake accepted");
                } catch (RuntimeException | LinkageError ignored) {
                    if (acceptedTestWorld) runtime.cancelTestWorld();
                    // The browser may have closed while Chromium dispatched the response.
                }
            });
            if (closed.get()) {
                response.cancel(false);
                return true;
            }
            try {
                Minecraft.getInstance().execute(() -> {
                if (closed.get() || response.isCancelled()) return;
                try {
                    CefFrame currentFrame = caller.getMainFrame();
                    if (!trusted(caller, currentFrame) || !sourceFrameId.equals(currentFrame.getIdentifier())) {
                        response.complete(error("UNTRUSTED_CONTEXT", "Документ изменился до выполнения команды."));
                        return;
                    }
                    dispatch(command, args).whenComplete((result, failure) -> {
                        if (failure == null) {
                            if (!response.complete(result) && "lobby.startTestWorld".equals(command)
                                    && result.get("ok").getAsBoolean()) runtime.cancelTestWorld();
                        }
                        else response.completeExceptionally(failure);
                    });
                } catch (RuntimeException | LinkageError failure) {
                    response.completeExceptionally(failure);
                }
                });
            } catch (RuntimeException | LinkageError failure) {
                response.completeExceptionally(failure);
            }
            return true;
        }

        @Override
        public void onQueryCanceled(CefBrowser caller, CefFrame frame, long id) {
            if (!ownedBrowser(caller)) return;
            CompletableFuture<?> response = pending.remove(id);
            if (response != null) response.cancel(false);
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        pending.values().forEach(request -> request.cancel(false));
        pending.clear();
        try {
            if (browser != null) router.cancelPending(browser, handler);
        } finally {
            try {
                client.removeMessageRouter(router);
            } finally {
                try {
                    router.removeHandler(handler);
                } finally {
                    router.dispose();
                }
            }
        }
    }
}
