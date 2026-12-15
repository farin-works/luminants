package org.luminants.client.net;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletionException;

import static org.junit.jupiter.api.Assertions.*;

/** Loopback HTTP fixture only, not the real Go backend. */
class BackendRestClientTest {
    private static final UUID PLAYER = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final UUID MATCH = UUID.fromString("22222222-2222-4222-8222-222222222222");
    private static final UUID SEASON = UUID.fromString("33333333-3333-4333-8333-333333333333");
    private static final UUID SERVER = UUID.fromString("44444444-4444-4444-8444-444444444444");
    private static final UUID ARENA = UUID.fromString("55555555-5555-4555-8555-555555555555");
    private static final String BEARER = "dummy-private-bearer";

    private HttpServer server;
    private BackendRestClient rest;
    private final List<String> paths = new ArrayList<>();

    @BeforeEach void setup() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::respond);
        server.start();
        rest = new BackendRestClient(URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build(), Runnable::run);
    }

    @AfterEach void stop() { server.stop(0); }

    private void respond(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getRawPath();
        String query = exchange.getRequestURI().getRawQuery();
        synchronized (paths) { paths.add(path + (query == null ? "" : "?" + query)); }
        String secret = exchange.getRequestHeaders().getFirst("Authorization");
        String response = "{}";
        int status = 200;
        if (path.equals("/v1/modes")) {
            assertNull(secret);
            response = "{\"items\":[{\"id\":\"sumo\",\"name\":\"Sumo\",\"bestOf\":5,\"enabled\":true},"
                    + "{\"id\":\"boxing\",\"name\":\"Boxing\",\"bestOf\":1,\"enabled\":true}]}";
        } else if (path.endsWith("/ratings")) {
            assertNull(secret);
            response = "{\"seasonId\":\"" + SEASON + "\",\"items\":[{" + rating() + "}]}";
        } else if (path.endsWith("/matches") && path.startsWith("/v1/players/")) {
            assertNull(secret);
            response = "{\"items\":[{\"matchId\":\"" + MATCH + "\",\"mode\":\"sumo\","
                    + "\"seasonId\":\"" + SEASON + "\",\"result\":null,\"winnerId\":null,"
                    + "\"opponent\":{\"playerId\":\"" + PLAYER + "\",\"nickname\":\"Example\"},"
                    + "\"eloBefore\":null,\"eloAfter\":null,\"eloDelta\":null,"
                    + "\"durationSeconds\":null,\"startedAt\":null,\"finishedAt\":null,\"finishReason\":null}],"
                    + "\"limit\":5,\"offset\":2}";
        } else if (path.equals("/v1/leaderboards/sumo")) {
            response = "{\"modeId\":\"sumo\",\"seasonId\":\"" + SEASON + "\","
                    + "\"items\":[{\"rank\":1,\"playerId\":\"" + PLAYER + "\",\"nickname\":\"Example\","
                    + "\"elo\":1300,\"matchesPlayed\":5,\"wins\":3,\"losses\":2,"
                    + "\"tier\":{\"name\":\"CALIBRATION\",\"level\":0,\"calibrating\":true,\"luminant\":false}}],"
                    + "\"limit\":5,\"offset\":0}";
        } else if (path.endsWith("/position")) {
            response = "{\"modeId\":\"sumo\",\"seasonId\":\"" + SEASON + "\","
                    + "\"playerId\":\"" + PLAYER + "\",\"position\":1}";
        } else if (path.equals("/v1/matches/" + MATCH)) {
            assertEquals("Bearer " + BEARER, secret);
            response = "{\"matchId\":\"" + MATCH + "\",\"modeId\":\"sumo\",\"seasonId\":\"" + SEASON + "\","
                    + "\"status\":\"FINISHED\",\"winnerId\":null,\"serverId\":\"" + SERVER + "\","
                    + "\"finishReason\":\"TECHNICAL\",\"createdAt\":\"2026-12-14T00:00:00Z\","
                    + "\"testMatch\":true,\"participants\":[{\"playerId\":\"" + PLAYER + "\","
                    + "\"nickname\":\"Example\",\"synthetic\":true,\"result\":null,\"eloBefore\":null,\"eloAfter\":null},"
                    + "{\"playerId\":\"" + SERVER + "\",\"nickname\":\"Guest\",\"synthetic\":true,"
                    + "\"result\":null,\"eloBefore\":null,\"eloAfter\":null}],\"eloBefore\":null,"
                    + "\"eloAfter\":null,\"durationSeconds\":0,\"roundsPlayed\":0,\"scoreA\":null,\"scoreB\":null,"
                    + "\"startedAt\":null,\"finishedAt\":\"2026-12-14T00:01:00Z\"}";
        } else if (path.endsWith("/connect-permit")) {
            assertEquals("POST", exchange.getRequestMethod());
            assertEquals("Bearer " + BEARER, secret);
            response = "{\"matchId\":\"" + MATCH + "\",\"serverId\":\"" + SERVER + "\","
                    + "\"arenaId\":\"" + ARENA + "\",\"serverAddress\":\"127.0.0.1:25565\","
                    + "\"token\":\"one-use-secret-test\",\"expiresInSeconds\":30}";
        } else if (path.equals("/v1/sessions/refresh")) {
            assertEquals("POST", exchange.getRequestMethod());
            assertEquals("Bearer " + BEARER, secret);
            response = "{\"token\":\"rotated-session-secret\",\"player_id\":\"" + PLAYER + "\","
                    + "\"expires_at\":\"2026-12-16T00:00:00Z\",\"proof_expires_at\":\"2026-12-17T00:00:00Z\"}";
        } else if (path.equals("/v1/leaderboards/none")) {
            status = 404;
            response = "{\"error\":{\"code\":\"NOT_FOUND\",\"message\":\"SECRET server text\"}}";
        } else if (path.equals("/v1/leaderboards/throttle")) {
            status = 429;
            response = "{\"error\":{\"code\":\"RATE_LIMITED\",\"message\":\"SECRET server text\"}}";
        } else {
            status = 404;
        }
        byte[] payload = response.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, payload.length);
        try (var body = exchange.getResponseBody()) { body.write(payload); }
    }

    private String rating() {
        return "\"playerId\":\"" + PLAYER + "\",\"modeId\":\"sumo\",\"seasonId\":\"" + SEASON + "\","
                + "\"elo\":1300,\"matchesPlayed\":5,\"wins\":3,\"losses\":2,"
                + "\"tier\":{\"name\":\"CONTENDER\",\"level\":3,\"calibrating\":false,\"luminant\":false}";
    }

    @Test void allPublicGetEndpointsParseOnlyServerSuppliedValues() {
        assertEquals(List.of("sumo", "boxing"), rest.modes().join().stream().map(BackendModels.Mode::id).toList());
        assertEquals(1300, rest.ratings(PLAYER).join().items().getFirst().elo());
        assertEquals("CONTENDER", rest.ratings(PLAYER).join().items().getFirst().tier().name());
        BackendModels.History history = rest.history(PLAYER, "sumo", 5, 2).join();
        assertEquals(5, history.limit());
        assertNull(history.items().getFirst().eloDelta()); // technical result has no rating
        BackendModels.Leaderboard leaderboard = rest.leaderboard("sumo", 5, 0).join();
        assertEquals("sumo", leaderboard.modeId());
        assertEquals(1, leaderboard.items().getFirst().rank());
        assertTrue(leaderboard.items().getFirst().tier().calibrating());
        assertEquals(1, rest.position("sumo", PLAYER).join().position());
        assertEquals(2, rest.match(MATCH, BEARER).join().participants().size());
        BackendModels.MatchDetails match = rest.match(MATCH, BEARER).join();
        assertTrue(match.testMatch());
        assertNull(match.eloDelta());
        assertNull(match.scoreA());
        assertEquals("TECHNICAL", match.finishReason());
        synchronized (paths) {
            assertTrue(paths.contains("/v1/players/" + PLAYER + "/matches?mode=sumo&limit=5&offset=2"));
            assertTrue(paths.contains("/v1/leaderboards/sumo?limit=5&offset=0"));
        }
    }

    @Test void permitAndRefreshUsePostBearerAndNeverExposeSecretInToString() {
        BackendModels.ConnectPermit permit = rest.connectPermit(MATCH, BEARER).join();
        assertEquals("127.0.0.1:25565", permit.serverAddress());
        assertEquals("one-use-secret-test", permit.token());
        assertEquals(30, permit.expiresInSeconds());
        assertEquals("ConnectPermit[REDACTED]", permit.toString());
        BackendModels.Session session = rest.refresh(BEARER).join();
        assertEquals(PLAYER, session.playerId());
        assertEquals(Instant.parse("2026-12-17T00:00:00Z"), session.proofExpiresAt());
        assertFalse(session.toString().contains("rotated-session-secret"));
    }

    @Test void errorsAreSafeAndResourceNamesCannotInjectUrls() {
        CompletionException notFound = assertThrows(CompletionException.class,
                () -> rest.leaderboard("none", 2, 0).join());
        assertEquals(BackendError.Code.NOT_FOUND, ((BackendError) notFound.getCause()).code());
        assertFalse(notFound.toString().contains("SECRET server text"));
        CompletionException throttle = assertThrows(CompletionException.class,
                () -> rest.leaderboard("throttle", 2, 0).join());
        assertEquals(BackendError.Code.RATE_LIMITED, ((BackendError) throttle.getCause()).code());
        assertThrows(IllegalArgumentException.class, () -> rest.leaderboard("../secret?token=x", 5, 0));
        assertThrows(IllegalArgumentException.class, () -> rest.history(PLAYER, "sumo", 101, 0));
        assertThrows(IllegalArgumentException.class, () -> rest.history(PLAYER, "sumo", 1, -1));
        assertThrows(IllegalArgumentException.class, () -> rest.match(MATCH, "token\nAuthorization: evil"));
    }

    @Test void refusesInsecureRemoteUriAndRedirectingBearerClient() {
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.ALWAYS).build();
        assertThrows(IllegalArgumentException.class,
                () -> new BackendRestClient(URI.create("https://example.org"), client, Runnable::run));
        assertThrows(IllegalArgumentException.class,
                () -> new BackendRestClient(URI.create("http://example.org"), HttpClient.newHttpClient(), Runnable::run));
        assertThrows(IllegalArgumentException.class,
                () -> new JdkWebSocketTransport(URI.create("ws://example.org/v1/realtime"), HttpClient.newHttpClient()));
        assertDoesNotThrow(() -> new JdkWebSocketTransport(
                URI.create("ws://127.0.0.1:8080/v1/realtime"), HttpClient.newHttpClient()));
    }
}
