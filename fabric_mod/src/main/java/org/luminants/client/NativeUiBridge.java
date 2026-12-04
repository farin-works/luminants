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
    private static final int MAX_QUERY_LENGTH = 16 * 1024;
    private static final Set<String> COMMANDS = Set.of(
            "state.get", "performance.get", "settings.get", "settings.apply", "settings.saveTab",
            "lobby.setMode", "lobby.setLeaderboardPage", "profile.setCountry",
            "profile.refresh", "backend.retry", "game.exit", "launcher.open"
    );

    private final CefBrowser browser;
    private final CefClient client;
    private final CefMessageRouter router;
    private final RouterHandler handler = new RouterHandler();
    private final LobbyRuntime runtime;
    private final LobbyPerformance performance;
    private final URI trustedOrigin;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final ConcurrentHashMap<Long, CompletableFuture<?>> pending = new ConcurrentHashMap<>();
    private long sentVersion = -1;
    private long lastPerformanceEvent;
    private JsonObject lastState;

    NativeUiBridge(CefBrowser browser, LocalUiServer resources, LobbyRuntime runtime, LobbyPerformance performance) {
        this.browser = browser;
        this.client = browser.getClient();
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

    /** Called on the Minecraft client thread; no synchronous JCEF request waits. */
    void tick() {
        if (closed.get()) return;
        long version = runtime.version();
        if (sentVersion != version) {
            JsonObject next = runtime.snapshot();
            JsonObject changes = new JsonObject();
            for (var field : next.entrySet()) {
                if (lastState == null || !field.getValue().equals(lastState.get(field.getKey())))
                    changes.add(field.getKey(), field.getValue().deepCopy());
            }
            if (lastState != null) for (var field : lastState.entrySet()) {
                if (!next.has(field.getKey())) changes.add(field.getKey(), JsonNull.INSTANCE);
            }
            lastState = next;
            sentVersion = version;
            JsonObject event = new JsonObject();
            event.addProperty("version", version);
            event.add("changes", changes);
            emit("state", event);
        }
        long now = System.nanoTime();
        if (now - lastPerformanceEvent >= 1_000_000_000L) {
            lastPerformanceEvent = now;
            emit("performance", performance.snapshot());
        }
    }

    private JsonObject snapshot() {
        JsonObject state = runtime.snapshot();
        state.add("performance", performance.snapshot());
        state.addProperty("windowActive", performance.windowActive());
        return state;
    }

    /** Only the exact main document of the browser created by this screen may call Java. */
    boolean trusted(CefBrowser caller, CefFrame frame) {
        if (closed.get() || caller != browser || frame == null || !frame.isValid() || !frame.isMain()) return false;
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

    private void emit(String kind, JsonObject payload) {
        if (closed.get()) return;
        try {
            CefFrame frame = browser.getMainFrame();
            if (!trusted(browser, frame)) return;
            JsonObject event = new JsonObject();
            event.addProperty("kind", kind);
            event.add("payload", payload);
            // Gson escapes script-sensitive text, including arbitrary account display names.
            frame.executeJavaScript(
                    "window.dispatchEvent(new CustomEvent('luminants:native', {detail:"
                            + event + "}));", frame.getURL(), 0);
        } catch (RuntimeException | LinkageError interrupted) {
            // Chromium may have destroyed its document between trust checking and dispatch.
            // A closed browser must never crash the Minecraft render thread.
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
        if ("state.get".equals(command) || "settings.get".equals(command)) {
            return CompletableFuture.completedFuture(success(snapshot()));
        }
        if ("performance.get".equals(command)) {
            return CompletableFuture.completedFuture(success(performance.snapshot()));
        }

        JsonObject action = new JsonObject();
        switch (command) {
            case "settings.apply" -> {
                action.addProperty("type", "applyOptions");
                if (args.has("native")) action.add("native", args.get("native").deepCopy());
                if (args.has("lobby")) action.add("lobby", args.get("lobby").deepCopy());
            }
            case "settings.saveTab" -> {
                action.addProperty("type", "setTab");
                if (args.has("tab")) action.add("tab", args.get("tab").deepCopy());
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

    private final class RouterHandler extends CefMessageRouterHandlerAdapter {
        @Override
        public boolean onQuery(CefBrowser caller, CefFrame frame, long id, String request,
                               boolean persistent, CefQueryCallback callback) {
            if (!trusted(caller, frame)) {
                callback.failure(403, "UNTRUSTED_CONTEXT");
                return true;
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
            } catch (RuntimeException invalid) {
                callback.success(error("INVALID_REQUEST", "Некорректный формат команды.").toString());
                return true;
            }
            if (!COMMANDS.contains(command)) {
                callback.success(error("UNKNOWN_COMMAND", "Неизвестная команда интерфейса.").toString());
                return true;
            }
            CompletableFuture<JsonObject> response = new CompletableFuture<>();
            pending.put(id, response);
            response.whenComplete((result, failure) -> {
                pending.remove(id, response);
                if (closed.get() || response.isCancelled()) return;
                try {
                    callback.success(failure == null ? result.toString()
                            : error("NATIVE_ERROR", "Нативная операция не выполнена.").toString());
                } catch (RuntimeException ignored) {
                    // The browser may have closed while Chromium dispatched the response.
                }
            });
            Minecraft.getInstance().execute(() -> {
                if (closed.get() || response.isCancelled()) return;
                try {
                    dispatch(command, args).whenComplete((result, failure) -> {
                        if (failure == null) response.complete(result);
                        else response.completeExceptionally(failure);
                    });
                } catch (RuntimeException failure) {
                    response.completeExceptionally(failure);
                }
            });
            return true;
        }

        @Override
        public void onQueryCanceled(CefBrowser caller, CefFrame frame, long id) {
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
            router.cancelPending(browser, handler);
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
