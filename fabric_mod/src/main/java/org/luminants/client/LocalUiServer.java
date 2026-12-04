package org.luminants.client;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.Headers;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Per-screen loopback-only web bridge. No external browser origin has access to
 * Luminants actions and no session token is sent to browser JavaScript.
 */
final class LocalUiServer implements AutoCloseable {
    private static final Map<String, String> CONTENT_TYPES = Map.ofEntries(
            Map.entry(".html", "text/html; charset=utf-8"),
            Map.entry(".css", "text/css; charset=utf-8"),
            Map.entry(".js", "text/javascript; charset=utf-8"),
            Map.entry(".json", "application/json; charset=utf-8"),
            Map.entry(".svg", "image/svg+xml"),
            Map.entry(".png", "image/png"),
            Map.entry(".jpg", "image/jpeg"),
            Map.entry(".jpeg", "image/jpeg"),
            Map.entry(".webp", "image/webp"),
            Map.entry(".woff2", "font/woff2"),
            Map.entry(".m4a", "audio/mp4"),
            Map.entry(".mp3", "audio/mpeg"),
            Map.entry(".webm", "video/webm")
    );
    private static final String RESOURCE_ROOT = "assets/luminants/web/";
    private static final int MAX_ACTION_BYTES = 4096;
    private static final String ACTION_TOKEN_HEADER = "X-Luminants-Action-Token";

    private final LobbyRuntime lobby;
    private final LobbyPerformance performance;
    private final HttpServer server;
    private final ExecutorService pool;
    private final String cookie;
    private final String actionToken;
    private final String origin;
    private final HttpClient images = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private volatile byte[] cachedSkin;
    private volatile long skinCacheTime;

    LocalUiServer(LobbyRuntime lobby, LobbyPerformance performance) throws IOException {
        this.lobby = lobby;
        this.performance = performance;
        try (InputStream index = LocalUiServer.class.getClassLoader().getResourceAsStream(RESOURCE_ROOT + "index.html")) {
            if (index == null) throw new IOException("Luminants UI assets missing: run pnpm build before Gradle");
        }
        byte[] secret = new byte[32];
        SecureRandom random = new SecureRandom();
        random.nextBytes(secret);
        cookie = "lm_ui=" + Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
        random.nextBytes(secret);
        actionToken = Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
        server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 16);
        origin = "http://127.0.0.1:" + server.getAddress().getPort();
        pool = Executors.newCachedThreadPool(task -> {
            Thread thread = new Thread(task, "luminants-local-ui");
            thread.setDaemon(true);
            return thread;
        });
        server.setExecutor(pool);
        server.createContext("/", this::handle);
        server.start();
    }

    String url() { return origin + "/"; }

    private void handle(HttpExchange exchange) throws IOException {
        try {
            var headers = exchange.getResponseHeaders();
            headers.set("Cache-Control", "no-store");
            headers.set("X-Content-Type-Options", "nosniff");
            headers.set("X-Frame-Options", "DENY");
            headers.set("Referrer-Policy", "no-referrer");
            headers.set("Cross-Origin-Resource-Policy", "same-origin");
            headers.set("Content-Security-Policy", "default-src 'self'; connect-src 'self'; img-src 'self' data:; media-src 'self'; font-src 'self' data:; style-src 'self' 'unsafe-inline'; script-src 'self'; object-src 'none'; frame-ancestors 'none'; base-uri 'self'; form-action 'none'");

            String host = exchange.getRequestHeaders().getFirst("Host");
            if (!("127.0.0.1:" + server.getAddress().getPort()).equals(host)) {
                reply(exchange, 403, "text/plain", "Forbidden".getBytes(StandardCharsets.UTF_8));
                return;
            }
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getPath();
            if (path == null || path.contains("..") || path.contains("\\") || path.indexOf('\0') >= 0) {
                reply(exchange, 404, "text/plain", new byte[0]);
                return;
            }
            if (path.equals("/api/state") || path.equals("/api/action") || path.equals("/api/skin")
                    || path.equals("/api/perf")) {
                if (!authorized(exchange)) {
                    reply(exchange, 403, "text/plain", new byte[0]);
                    return;
                }
                switch (path) {
                    case "/api/state" -> {
                        if (!method.equals("GET")) { reply(exchange, 405, "text/plain", new byte[0]); return; }
                        JsonObject state = lobby.snapshot();
                        state.addProperty("windowActive", performance.windowActive());
                        state.add("performance", performance.snapshot());
                        // Only authenticated, same-origin state requests receive the
                        // per-screen anti-CSRF token. This is NOT a game/session credential.
                        headers.set(ACTION_TOKEN_HEADER, actionToken);
                        reply(exchange, 200, "application/json; charset=utf-8",
                                state.toString().getBytes(StandardCharsets.UTF_8));
                    }
                    case "/api/perf" -> {
                        if (!method.equals("GET")) { reply(exchange, 405, "text/plain", new byte[0]); return; }
                        reply(exchange, 200, "application/json; charset=utf-8",
                                performance.snapshot().toString().getBytes(StandardCharsets.UTF_8));
                    }
                    case "/api/action" -> {
                        if (!method.equals("POST") || !acceptsActionHeaders(exchange.getRequestHeaders(), actionToken)
                                || !"application/json".equalsIgnoreCase(String.valueOf(exchange.getRequestHeaders().getFirst("Content-Type")).split(";")[0])) {
                            reply(exchange, 403, "text/plain", new byte[0]);
                            return;
                        }
                        byte[] body;
                        try (InputStream input = exchange.getRequestBody()) {
                            body = input.readNBytes(MAX_ACTION_BYTES + 1);
                        }
                        if (body.length > MAX_ACTION_BYTES) {
                            reply(exchange, 413, "text/plain", new byte[0]);
                            return;
                        }
                        JsonObject action;
                        try { action = JsonParser.parseString(new String(body, StandardCharsets.UTF_8)).getAsJsonObject(); }
                        catch (RuntimeException invalid) {
                            reply(exchange, 400, "text/plain", new byte[0]);
                            return;
                        }
                        boolean accepted = lobby.action(action);
                        reply(exchange, accepted ? 200 : 400, "application/json; charset=utf-8",
                                (accepted ? "{\"ok\":true}" : "{\"ok\":false}").getBytes(StandardCharsets.UTF_8));
                    }
                    case "/api/skin" -> {
                        if (!method.equals("GET") || !lobby.snapshot().get("authenticated").getAsBoolean()) {
                            reply(exchange, 404, "text/plain", new byte[0]);
                            return;
                        }
                        byte[] skin = skin();
                        reply(exchange, skin == null ? 404 : 200, "image/png", skin == null ? new byte[0] : skin);
                    }
                    default -> { }
                }
                return;
            }
            if (!method.equals("GET") && !method.equals("HEAD")) {
                reply(exchange, 405, "text/plain", new byte[0]);
                return;
            }
            if (path.equals("/")) {
                headers.add("Set-Cookie", cookie + "; Path=/; HttpOnly; SameSite=Strict");
                path = "/index.html";
            }
            // Vite uses /assets/*.js and /assets/*.css from the bundled dist.
            if (!path.matches("/[a-zA-Z0-9/_+%.\\-]+")) {
                reply(exchange, 404, "text/plain", new byte[0]);
                return;
            }
            if (path.equals("/media/lobby_bg.webm") || path.equals("/media/lobby_bg_720.webm")) {
                serveVideo(exchange, method, path);
                return;
            }
            byte[] bytes;
            try (InputStream resource = LocalUiServer.class.getClassLoader().getResourceAsStream(RESOURCE_ROOT + path.substring(1))) {
                if (resource == null) {
                    reply(exchange, 404, "text/plain", new byte[0]);
                    return;
                }
                bytes = resource.readAllBytes();
            }
            String contentType = "application/octet-stream";
            for (var entry : CONTENT_TYPES.entrySet()) {
                if (path.toLowerCase().endsWith(entry.getKey())) {
                    contentType = entry.getValue();
                    break;
                }
            }
            if (method.equals("HEAD")) {
                headers.set("Content-Type", contentType);
                exchange.sendResponseHeaders(200, -1);
                return;
            }
            serveRange(exchange, contentType, bytes);
        } catch (RuntimeException runtime) {
            try { reply(exchange, 500, "text/plain", new byte[0]); }
            catch (IOException ignored) { }
        } finally {
            exchange.close();
        }
    }

    private boolean authorized(HttpExchange exchange) {
        return authorizedHeaders(exchange.getRequestHeaders(), cookie, origin);
    }

    static boolean authorizedHeaders(Headers headers, String cookie, String origin) {
        String supplied = headers.getFirst("Cookie");
        if (supplied == null || !Arrays.stream(supplied.split(";"))
                .map(String::trim).anyMatch(cookie::equals)) return false;
        String originHeader = headers.getFirst("Origin");
        return originHeader == null || originHeader.equals(origin);
    }

    /** Chromium with MCEF's --disable-web-security can omit Origin on a same-origin POST.
     * Never allow that omission to bypass CSRF protection: require a secret delivered
     * only by the authenticated GET /api/state, and reject foreign fetch metadata.
     */
    static boolean acceptsActionHeaders(Headers headers, String expectedActionToken) {
        String site = headers.getFirst("Sec-Fetch-Site");
        if (site != null && !site.equals("same-origin") && !site.equals("none")) return false;
        String supplied = headers.getFirst(ACTION_TOKEN_HEADER);
        if (supplied == null || supplied.length() != expectedActionToken.length()) return false;
        return MessageDigest.isEqual(expectedActionToken.getBytes(StandardCharsets.US_ASCII),
                supplied.getBytes(StandardCharsets.US_ASCII));
    }

    private byte[] skin() {
        JsonObject state = lobby.snapshot();
        if (!state.has("account") || !state.get("account").isJsonObject()) return null;
        String nickname = LobbyRuntime.jsonString(state.getAsJsonObject("account"), "nickname");
        if (!nickname.matches("[A-Za-z0-9_]{1,16}")) return null;
        if (cachedSkin != null && System.currentTimeMillis() - skinCacheTime < 300_000) return cachedSkin;
        try {
            HttpResponse<String> metadata = images.send(
                    HttpRequest.newBuilder(URI.create("https://skinsystem.ely.by/textures/" + nickname))
                            .timeout(Duration.ofSeconds(5)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            if (metadata.statusCode() == 200 && metadata.body().length() < 8192) {
                JsonObject response = JsonParser.parseString(metadata.body()).getAsJsonObject();
                JsonObject skinInfo = response.has("SKIN") && response.get("SKIN").isJsonObject()
                        ? response.getAsJsonObject("SKIN") : null;
                JsonObject modelInfo = skinInfo != null && skinInfo.has("metadata")
                        && skinInfo.get("metadata").isJsonObject()
                        ? skinInfo.getAsJsonObject("metadata") : null;
                lobby.skinModel(nickname, modelInfo != null && "slim".equals(
                        LobbyRuntime.jsonString(modelInfo, "model")) ? "slim" : "wide");
            }
        } catch (Exception ignored) {
            // Missing metadata falls back to the classic model. Pixel data is
            // still validated independently before it enters Chromium.
        }
        URI url = URI.create("https://skinsystem.ely.by/skins/" + nickname + ".png");
        try {
            HttpRequest req = HttpRequest.newBuilder(url).timeout(Duration.ofSeconds(7)).GET().build();
            HttpResponse<InputStream> response = images.send(req, HttpResponse.BodyHandlers.ofInputStream());
            if (response.statusCode() == 301 || response.statusCode() == 302) {
                // Ely.by intentionally redirects skin requests to a plain-HTTP
                // storage URL. Upgrade its exact own skin asset to HTTPS, never
                // follow arbitrary host redirects or downgrade transport.
                response.body().close();
                String location = response.headers().firstValue("Location").orElse("");
                URI redirected = URI.create(location);
                if (!"ely.by".equalsIgnoreCase(redirected.getHost())
                        || redirected.getPort() != -1
                        || redirected.getUserInfo() != null
                        || redirected.getQuery() != null
                        || redirected.getFragment() != null
                        || !redirected.getPath().matches("/storage/skins/[0-9a-f]{32}\\.png")) {
                    return null;
                }
                URI secured = URI.create("https://ely.by" + redirected.getRawPath());
                response = images.send(HttpRequest.newBuilder(secured)
                        .timeout(Duration.ofSeconds(7)).GET().build(),
                        HttpResponse.BodyHandlers.ofInputStream());
            }
            try (InputStream input = response.body()) {
                if (response.statusCode() != 200) return null;
                byte[] bytes = input.readNBytes(512 * 1024 + 1);
                if (bytes.length > 512 * 1024 || bytes.length < 100) return null;
                if (bytes[0] != (byte) 0x89 || bytes[1] != 0x50 || bytes[2] != 0x4e || bytes[3] != 0x47) return null;
                BufferedImage png = ImageIO.read(new java.io.ByteArrayInputStream(bytes));
                if (png == null || png.getWidth() != 64 || (png.getHeight() != 64 && png.getHeight() != 32)) return null;
                cachedSkin = bytes;
                skinCacheTime = System.currentTimeMillis();
                return bytes;
            }
        } catch (Exception unavailable) {
            return null;
        }
    }

    private static void reply(HttpExchange exchange, int status, String type, byte[] bytes) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", type);
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) try (var output = exchange.getResponseBody()) { output.write(bytes); }
    }

    // Stream directly from the packaged resource. Do not allocate the entire
    // video on every Chromium seek / range request.
    private static void serveVideo(HttpExchange exchange, String method, String path) throws IOException {
        var url = LocalUiServer.class.getClassLoader().getResource(RESOURCE_ROOT + path.substring(1));
        if (url == null) { reply(exchange, 404, "text/plain", new byte[0]); return; }
        var connection = url.openConnection();
        long length = connection.getContentLengthLong();
        if (length <= 0) { reply(exchange, 500, "text/plain", new byte[0]); return; }
        var headers = exchange.getResponseHeaders();
        headers.set("Content-Type", "video/webm");
        headers.set("Accept-Ranges", "bytes");
        long first = 0, last = length - 1;
        String range = exchange.getRequestHeaders().getFirst("Range");
        int status = 200;
        if (range != null) {
            try {
                if (!range.matches("bytes=(?:\\d+-\\d*|-\\d+)")) throw new NumberFormatException();
                String[] parts = range.substring(6).split("-", -1);
                if (parts[0].isEmpty()) {
                    long suffix = Long.parseLong(parts[1]);
                    if (suffix <= 0) throw new NumberFormatException();
                    first = Math.max(0, length - suffix);
                } else {
                    first = Long.parseLong(parts[0]);
                    if (!parts[1].isEmpty()) last = Math.min(last, Long.parseLong(parts[1]));
                }
                if (first >= length || last < first) throw new NumberFormatException();
            } catch (NumberFormatException invalid) {
                headers.set("Content-Range", "bytes */" + length);
                exchange.sendResponseHeaders(416, -1);
                return;
            }
            status = 206;
            headers.set("Content-Range", "bytes " + first + "-" + last + "/" + length);
        }
        long count = last - first + 1;
        headers.set("Content-Length", Long.toString(count));
        if (method.equals("HEAD")) { exchange.sendResponseHeaders(status, -1); return; }
        try (var input = connection.getInputStream()) {
            input.skipNBytes(first);
            exchange.sendResponseHeaders(status, count);
            try (var output = exchange.getResponseBody()) {
                byte[] buffer = new byte[64 * 1024];
                while (count > 0) {
                    int read = input.read(buffer, 0, (int) Math.min(buffer.length, count));
                    if (read < 0) throw new IOException("Truncated packaged video");
                    output.write(buffer, 0, read);
                    count -= read;
                }
            }
        }
    }

    private static void serveRange(HttpExchange exchange, String type, byte[] content) throws IOException {
        String rawRange = exchange.getRequestHeaders().getFirst("Range");
        exchange.getResponseHeaders().set("Accept-Ranges", "bytes");
        if (rawRange != null && rawRange.matches("bytes=\\d+-\\d*")) {
            String[] parts = rawRange.substring("bytes=".length()).split("-", 2);
            try {
                long first = Long.parseLong(parts[0]);
                long last = parts.length > 1 && !parts[1].isBlank() ? Long.parseLong(parts[1]) : content.length - 1L;
                if (first >= 0 && first < content.length && last >= first) {
                    int a = (int) first;
                    int b = (int) Math.min(last, content.length - 1L);
                    exchange.getResponseHeaders().set("Content-Range", "bytes " + a + "-" + b + "/" + content.length);
                    reply(exchange, 206, type, Arrays.copyOfRange(content, a, b + 1));
                    return;
                }
            } catch (NumberFormatException ignored) { }
            exchange.getResponseHeaders().set("Content-Range", "bytes */" + content.length);
            reply(exchange, 416, type, new byte[0]);
            return;
        }
        reply(exchange, 200, type, content);
    }

    @Override public void close() {
        server.stop(0);
        pool.shutdownNow();
        cachedSkin = null;
    }
}
