package org.luminants.client;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.client.User;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Owns Ely.by join, backend session token and the WebSocket lifecycle.
 *
 * The Ely.by token never enters the native presentation state, logs, or backend. Backend proof is
 * based on its own challenge + Ely.by hasJoined, not on an untrusted nickname.
 */
final class RealtimeClient implements AutoCloseable {
    private static final Gson GSON = new Gson();
    private static final URI ELY_JOIN = URI.create("https://authserver.ely.by/session/join");
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);
    private static final int MAX_MESSAGE = 32 * 1024;
    private final LobbyRuntime lobby;
    private final User gameIdentity;
    private final URI base;
    private final HttpClient http;
    private final ScheduledExecutorService clock = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread t = new Thread(task, "luminants-realtime");
        t.setDaemon(true);
        return t;
    });
    private final AtomicInteger attempts = new AtomicInteger();
    private final AtomicInteger generations = new AtomicInteger();
    private final AtomicBoolean refreshInProgress = new AtomicBoolean();
    private volatile WebSocket websocket;
    private volatile String backendToken;
    private volatile Instant sessionExpiry;
    private volatile boolean stopped;
    private volatile boolean fatalAuthError;
    private volatile boolean authorizedSocket;

    RealtimeClient(LobbyRuntime lobby, User user) {
        this.lobby = lobby;
        this.gameIdentity = user;
        String configured = System.getProperty("luminants.backend.url", "http://127.0.0.1:8080");
        base = validatedBase(configured);
        http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(8))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        clock.scheduleAtFixedRate(this::heartbeat, 20, 20, TimeUnit.SECONDS);
    }

    static URI validatedBase(String configured) {
        URI uri = URI.create(Objects.requireNonNull(configured)).normalize();
        String host = uri.getHost();
        boolean local = "localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host) || "::1".equals(host);
        if (!(uri.getScheme().equals("https") || (local && uri.getScheme().equals("http")))
                || host == null || uri.getUserInfo() != null || uri.getQuery() != null
                || uri.getFragment() != null || !(uri.getPath().isEmpty() || uri.getPath().equals("/"))) {
            throw new IllegalArgumentException("Luminants backend must use HTTPS (HTTP allowed only on localhost)");
        }
        return URI.create(uri.toString().replaceAll("/+$", ""));
    }

    void start() { clock.execute(this::connect); }

    boolean isAuthorized() { return !stopped && !fatalAuthError && authorizedSocket && websocket != null; }

    void retry() {
        clock.execute(() -> {
            if (stopped) return;
            fatalAuthError = false;
            attempts.set(0);
            generations.incrementAndGet();
            WebSocket old = websocket;
            websocket = null;
            authorizedSocket = false;
            if (old != null) old.abort();
            connect();
        });
    }

    private void connect() {
        if (stopped || fatalAuthError) return;
        int generation = generations.incrementAndGet();
        lobby.phase(backendToken == null ? "CONNECTING_TO_BACKEND" : "LOADING_PROFILE");
        lobby.connection(attempts.get() == 0 ? "CONNECTING" : "RECONNECTING");
        String wsScheme = base.getScheme().equals("https") ? "wss" : "ws";
        URI endpoint = URI.create(wsScheme + "://" + base.getRawAuthority() + "/v1/realtime");
        http.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(8))
                .buildAsync(endpoint, new Connection(generation))
                .whenComplete((ws, error) -> {
                    if (error != null) disconnected(generation);
                });
    }

    private void disconnected(int generation) {
        if (stopped || fatalAuthError || generation != generations.get()) return;
        authorizedSocket = false;
        websocket = null;
        lobby.reconnecting();
        int n = Math.min(attempts.incrementAndGet(), 8);
        long max = Math.min(30_000L, 650L * (1L << Math.min(n, 6)));
        long delay = Math.max(200L, max / 2 + ThreadLocalRandom.current().nextLong(max / 2 + 1));
        // Invalidate this generation before scheduling so close/error callbacks cannot stack retries.
        if (generations.compareAndSet(generation, generation + 1)) {
            clock.schedule(this::connect, delay, TimeUnit.MILLISECONDS);
        }
    }

    private void heartbeat() {
        if (stopped) return;
        WebSocket socket = websocket;
        if (socket != null && authorizedSocket) {
            send(socket, "ping", new JsonObject());
        }
        Instant expiry = sessionExpiry;
        if (backendToken != null && authorizedSocket && expiry != null
                && Instant.now().isAfter(expiry.minus(Duration.ofMinutes(5)))
                && refreshInProgress.compareAndSet(false, true)) {
            String tokenAtStart = backendToken;
            request("/v1/sessions/refresh", "POST", null, tokenAtStart)
                    .whenComplete((json, error) -> {
                        refreshInProgress.set(false);
                        if (error != null || json == null) {
                            sessionExpiry = null;
                            backendToken = null;
                            WebSocket ws = websocket;
                            if (ws != null) ws.abort();
                            return;
                        }
                        String renewed = LobbyRuntime.jsonString(json, "token");
                        if (renewed.isBlank()) return;
                        backendToken = renewed;
                        sessionExpiry = parseInstant(LobbyRuntime.jsonString(json, "expires_at"));
                        WebSocket ws = websocket;
                        if (ws != null) ws.abort(); // reconnect resumes the newly rotated token
                    });
        }
    }

    private void onAuthenticated(JsonObject result) {
        JsonObject session = object(result, "session");
        JsonObject player = object(result, "player");
        if (session == null || player == null) {
            fatal("AUTHENTICATION_FAILED", "Сервер вернул неполный ответ авторизации.");
            return;
        }
        String token = LobbyRuntime.jsonString(session, "token");
        String id = LobbyRuntime.jsonString(player, "id");
        String nickname = LobbyRuntime.jsonString(player, "nickname");
        String elyUuid = LobbyRuntime.jsonString(result, "ely_uuid");
        if (token.isBlank() || token.length() > 1024 || id.isBlank() || nickname.isBlank() || elyUuid.isBlank()) {
            fatal("AUTHENTICATION_FAILED", "Сервер вернул некорректную сессию.");
            return;
        }
        backendToken = token; // Native memory only, never stored or exposed through JSON.
        sessionExpiry = parseInstant(LobbyRuntime.jsonString(session, "expires_at"));
        authorizedSocket = true;
        attempts.set(0);
        lobby.phase("CREATING_LUMINANTS_SESSION");
        lobby.authenticated(id, elyUuid, nickname);
    }

    private void onResumed(JsonObject result) {
        String id = LobbyRuntime.jsonString(result, "playerId");
        if (id.isBlank()) {
            fatal("AUTHENTICATION_FAILED", "Сервер отклонил восстановление сессии.");
            return;
        }
        authorizedSocket = true;
        attempts.set(0);
        lobby.resumed(id);
    }

    private void onChallenge(WebSocket socket, JsonObject result) {
        String challenge = LobbyRuntime.jsonString(result, "challenge_id");
        String serverId = LobbyRuntime.jsonString(result, "server_id");
        if (!challenge.matches("[0-9a-f]{40}") || !serverId.matches("[0-9a-f]{40}")) {
            fatal("PROTOCOL_UNSUPPORTED", "Backend прислал неподдерживаемый challenge.");
            return;
        }
        lobby.phase("CHECKING_ELYBY_SESSION");
        JsonObject join = new JsonObject();
        join.addProperty("accessToken", gameIdentity.getAccessToken());
        join.addProperty("selectedProfile", gameIdentity.getProfileId().toString().replace("-", ""));
        join.addProperty("serverId", serverId);

        HttpRequest request = HttpRequest.newBuilder(ELY_JOIN)
                .timeout(REQUEST_TIMEOUT)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(join)))
                .build();
        // Do not log the HTTP request, its body or response: it contains the Ely.by access token.
        http.sendAsync(request, HttpResponse.BodyHandlers.discarding())
                .whenComplete((response, error) -> {
                    if (stopped || socket != websocket) return;
                    if (error != null) {
                        fatal("ELYBY_UNAVAILABLE", "Ely.by недоступен. Повторите подключение.");
                    } else if (response.statusCode() == 204) {
                        lobby.phase("VERIFYING_IDENTITY");
                        JsonObject verify = new JsonObject();
                        verify.addProperty("challengeId", challenge);
                        send(socket, "auth.verify", verify);
                    } else if (response.statusCode() == 401 || response.statusCode() == 403) {
                        fatal("SESSION_EXPIRED", "Сессия Ely.by истекла. Войдите в аккаунт через Launcher.");
                    } else {
                        fatal("AUTHENTICATION_FAILED", "Ely.by отклонил подтверждение игровой сессии.");
                    }
                });
    }

    private void process(WebSocket socket, String message) {
        if (stopped || socket != websocket) return;
        JsonObject frame;
        try {
            frame = JsonParser.parseString(message).getAsJsonObject();
        } catch (RuntimeException invalid) {
            fatal("PROTOCOL_UNSUPPORTED", "Backend вернул некорректное сообщение.");
            return;
        }
        if (!frame.has("v") || frame.get("v").getAsInt() != 1) {
            fatal("PROTOCOL_UNSUPPORTED", "Неподдерживаемая версия протокола.");
            return;
        }
        String type = LobbyRuntime.jsonString(frame, "type");
        JsonObject data = object(frame, "data");
        if (data == null) data = new JsonObject();
        switch (type) {
            case "auth.challenge" -> onChallenge(socket, data);
            case "auth.authenticated" -> onAuthenticated(data);
            case "auth.resumed" -> onResumed(data);
            case "session.snapshot" -> {
                // Backend's snapshot isn't a proof of identity. The HTTP /me gate
                // must still complete before LOBBY_READY is rendered.
            }
            case "match.found", "match.ready", "match.started", "match.finished",
                    "match.cancelled", "match.technical_failure" -> {
                // Matchmaking is disabled in this iteration. Reconcile rating/history
                // only if an external authoritative match event changes public data.
                if (authorizedSocket) lobby.refreshModeData();
            }
            case "error" -> {
                String code = LobbyRuntime.jsonString(data, "code");
                if (!authorizedSocket) {
                    if (backendToken != null && "REQUEST_FAILED".equals(code)) {
                        // Resume token was rejected: try a fresh Ely.by challenge.
                        backendToken = null;
                        sessionExpiry = null;
                        lobby.phase("CHECKING_ELYBY_SESSION");
                        JsonObject payload = new JsonObject();
                        payload.addProperty("username", gameIdentity.getName());
                        send(socket, "auth.challenge", payload);
                    } else {
                        fatal("AUTHENTICATION_FAILED", "Backend отклонил проверку Ely.by.");
                    }
                } else if ("SESSION_EXPIRED".equals(code)) {
                    backendToken = null;
                    sessionExpiry = null;
                    authorizedSocket = false;
                    fatal("SESSION_EXPIRED", "Сессия Luminants завершилась. Повторите проверку.");
                }
            }
            default -> {
                // Ignore future server events; no surprise match transitions.
            }
        }
    }

    private void fatal(String code, String message) {
        fatalAuthError = true;
        authorizedSocket = false;
        lobby.failure(code, message);
        WebSocket ws = websocket;
        if (ws != null) ws.abort();
    }

    /** Called if the launcher Ely.by profile does not match backend's verification. */
    void abort() {
        fatalAuthError = true;
        WebSocket ws = websocket;
        if (ws != null) ws.abort();
    }

    private void send(WebSocket socket, String type, JsonObject data) {
        JsonObject packet = new JsonObject();
        packet.addProperty("v", 1);
        packet.addProperty("type", type);
        packet.addProperty("requestId", java.util.UUID.randomUUID().toString());
        packet.add("data", data);
        try {
            socket.sendText(GSON.toJson(packet), true)
                    .exceptionally(error -> { socket.abort(); return null; });
        } catch (RuntimeException error) {
            socket.abort();
        }
    }

    CompletableFuture<JsonObject> get(String path, boolean authenticated) {
        return request(path, "GET", null, authenticated ? backendToken : null);
    }

    CompletableFuture<JsonObject> patch(String path, JsonObject body) {
        if (backendToken == null) return CompletableFuture.failedFuture(new IllegalStateException("Not authenticated"));
        return request(path, "PATCH", body, backendToken);
    }

    private CompletableFuture<JsonObject> request(String path, String method, JsonObject body, String token) {
        try {
            // Paths originate only from fixed native code, never directly from browser input.
            if (!path.startsWith("/v1/")) throw new IllegalArgumentException("Invalid API path");
            HttpRequest.Builder request = HttpRequest.newBuilder(base.resolve(path))
                    .timeout(REQUEST_TIMEOUT)
                    .header("Accept", "application/json");
            if (token != null) request.header("Authorization", "Bearer " + token);
            if (body == null) request.method(method, HttpRequest.BodyPublishers.noBody());
            else request.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(GSON.toJson(body)));
            return http.sendAsync(request.build(), HttpResponse.BodyHandlers.ofString())
                    .thenApply(response -> {
                        if (response.statusCode() < 200 || response.statusCode() > 299
                                || response.body().length() > 1024 * 1024) {
                            throw new CompletionException(new IllegalStateException("API unavailable"));
                        }
                        try {
                            return JsonParser.parseString(response.body()).getAsJsonObject();
                        } catch (RuntimeException invalid) {
                            throw new CompletionException(new IllegalStateException("Invalid API JSON"));
                        }
                    });
        } catch (RuntimeException invalid) {
            return CompletableFuture.failedFuture(invalid);
        }
    }

    private static JsonObject object(JsonObject from, String key) {
        return from.has(key) && from.get(key).isJsonObject() ? from.getAsJsonObject(key) : null;
    }

    private static Instant parseInstant(String input) {
        try { return Instant.parse(input); }
        catch (RuntimeException invalid) { return null; }
    }

    private final class Connection implements WebSocket.Listener {
        private final int generation;
        private final StringBuilder frame = new StringBuilder();

        private Connection(int generation) { this.generation = generation; }

        @Override public void onOpen(WebSocket socket) {
            WebSocket.Listener.super.onOpen(socket);
            if (stopped || generation != generations.get()) { socket.abort(); return; }
            websocket = socket;
            lobby.connection("AUTHENTICATING");
            if (backendToken != null) {
                JsonObject resume = new JsonObject();
                resume.addProperty("token", backendToken);
                send(socket, "auth.resume", resume);
            } else {
                lobby.phase("CHECKING_ELYBY_SESSION");
                JsonObject challenge = new JsonObject();
                challenge.addProperty("username", gameIdentity.getName());
                send(socket, "auth.challenge", challenge);
            }
        }

        @Override public CompletionStage<?> onText(WebSocket socket, CharSequence chunk, boolean last) {
            try {
                if (generation == generations.get()) {
                    if (frame.length() + chunk.length() > MAX_MESSAGE) {
                        fatal("PROTOCOL_UNSUPPORTED", "Сообщение backend слишком большое.");
                        return CompletableFuture.completedFuture(null);
                    }
                    frame.append(chunk);
                    if (last) {
                        String packet = frame.toString();
                        frame.setLength(0);
                        process(socket, packet);
                    }
                }
            } finally {
                socket.request(1);
            }
            return CompletableFuture.completedFuture(null);
        }

        @Override public CompletionStage<?> onPing(WebSocket socket, java.nio.ByteBuffer message) {
            socket.request(1);
            return socket.sendPong(message);
        }

        @Override public CompletionStage<?> onPong(WebSocket socket, java.nio.ByteBuffer message) {
            socket.request(1);
            return CompletableFuture.completedFuture(null);
        }

        @Override public CompletionStage<?> onClose(WebSocket socket, int statusCode, String reason) {
            disconnected(generation);
            return CompletableFuture.completedFuture(null);
        }

        @Override public void onError(WebSocket socket, Throwable error) {
            disconnected(generation);
        }
    }

    @Override public void close() {
        stopped = true;
        generations.incrementAndGet();
        WebSocket socket = websocket;
        websocket = null;
        backendToken = null;
        sessionExpiry = null;
        if (socket != null) socket.abort();
        clock.shutdownNow();
    }
}
