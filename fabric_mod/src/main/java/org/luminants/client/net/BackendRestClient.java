package org.luminants.client.net;

import com.google.gson.JsonObject;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

/**
 * Async, bounded-body REST adapter for the public OpenAPI v1 endpoints.
 * HTTP is permitted only for localhost/127.0.0.1; deployment must use HTTPS.
 * Does not log URLs, bearer tokens, response bodies or sensitive errors.
 */
public final class BackendRestClient implements RestGateway {
    private static final int MAX_BODY = 1_048_576;
    private final HttpClient http;
    private final URI base;
    private final Executor parser;

    public BackendRestClient(URI base, HttpClient http, Executor parser) {
        this.base = Objects.requireNonNull(base);
        this.http = Objects.requireNonNull(http);
        this.parser = Objects.requireNonNull(parser);
        if (http.followRedirects() != HttpClient.Redirect.NEVER) {
            throw new IllegalArgumentException("REST bearer transport must never follow redirects");
        }
        String scheme = base.getScheme();
        if ((!"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme))
                || base.getHost() == null || base.getRawUserInfo() != null
                || base.getRawQuery() != null || base.getRawFragment() != null
                || !base.getPath().matches("/?")
                || ("http".equalsIgnoreCase(scheme) && !loopback(base.getHost()))) {
            throw new IllegalArgumentException("Only HTTPS or loopback HTTP API root is supported");
        }
    }

    private static boolean loopback(String host) {
        return "localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host)
                || "::1".equals(host) || "[::1]".equals(host);
    }

    private String resource(String value) {
        if (value == null || !value.matches("[a-zA-Z0-9_-]{1,64}")) {
            throw new IllegalArgumentException("Invalid resource identifier");
        }
        return value;
    }

    private static String page(int limit, int offset) {
        if (limit < 1 || limit > 100 || offset < 0 || offset > 10_000) {
            throw new IllegalArgumentException("Invalid pagination");
        }
        return "limit=" + limit + "&offset=" + offset;
    }

    private CompletableFuture<JsonObject> call(String method, String path, String bearer) {
        if (!path.startsWith("/v1/") || path.indexOf('#') >= 0) {
            throw new IllegalArgumentException("Only public versioned paths supported");
        }
        // URI resolution with an absolute, fixed path. Never interpolate a token into URI.
        URI uri = URI.create(base.getScheme() + "://" + base.getRawAuthority() + path);
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .header("Accept", "application/json")
                .timeout(Duration.ofSeconds(10));
        if (bearer != null) {
            if (bearer.isBlank() || bearer.indexOf('\r') >= 0 || bearer.indexOf('\n') >= 0) {
                throw new IllegalArgumentException("Invalid bearer credential");
            }
            builder.header("Authorization", "Bearer " + bearer);
        }
        HttpRequest request = ("POST".equals(method)
                ? builder.POST(HttpRequest.BodyPublishers.noBody())
                : builder.GET()).build();
        // Consume and bound the entire response within HttpClient's async
        // completion. A streaming InputStream would finish the HTTP future
        // after headers, leaving readNBytes blocked past the request deadline.
        return http.sendAsync(request,
                        HttpResponse.BodyHandlers.limiting(HttpResponse.BodyHandlers.ofByteArray(), MAX_BODY))
                .orTimeout(12, TimeUnit.SECONDS)
                .thenApplyAsync(response -> {
                    if (response.statusCode() != 200) throw BackendError.http(response.statusCode());
                    return NetJson.parse(new String(response.body(), StandardCharsets.UTF_8));
                }, parser).exceptionallyCompose(failure -> {
                    Throwable root = failure instanceof CompletionException && failure.getCause() != null
                            ? failure.getCause() : failure;
                    if (root instanceof BackendError error) return CompletableFuture.failedFuture(error);
                    if (root instanceof java.util.concurrent.TimeoutException)
                        return CompletableFuture.failedFuture(new BackendError(BackendError.Code.TIMEOUT));
                    return CompletableFuture.failedFuture(new BackendError(BackendError.Code.OFFLINE));
                });
    }

    private static BackendModels.Tier tier(JsonObject tier) {
        if (tier == null) return null;
        return new BackendModels.Tier(NetJson.string(tier, "name"),
                NetJson.integer(tier, "level"), NetJson.optionalInteger(tier, "cadet"),
                NetJson.bool(tier, "calibrating"), NetJson.bool(tier, "luminant"));
    }

    private static BackendModels.Rating rating(JsonObject value) {
        return new BackendModels.Rating(NetJson.uuid(value, "playerId"),
                NetJson.string(value, "modeId"), NetJson.uuid(value, "seasonId"),
                NetJson.integer(value, "elo"), NetJson.integer(value, "matchesPlayed"),
                NetJson.integer(value, "wins"), NetJson.integer(value, "losses"),
                tier(NetJson.optionalObject(value, "tier")));
    }

    @Override public CompletableFuture<List<BackendModels.Mode>> modes() {
        return call("GET", "/v1/modes", null).thenApply(obj -> NetJson.array(obj, "items", mode ->
                new BackendModels.Mode(NetJson.string(mode, "id"), NetJson.string(mode, "name"),
                        NetJson.integer(mode, "bestOf"), NetJson.bool(mode, "enabled"))));
    }

    @Override public CompletableFuture<BackendModels.Ratings> ratings(UUID playerId) {
        return call("GET", "/v1/players/" + Objects.requireNonNull(playerId) + "/ratings", null)
                .thenApply(obj -> new BackendModels.Ratings(NetJson.uuid(obj, "seasonId"),
                        NetJson.array(obj, "items", BackendRestClient::rating)));
    }

    @Override public CompletableFuture<BackendModels.History> history(UUID playerId, String modeId,
                                                                       int limit, int offset) {
        return call("GET", "/v1/players/" + Objects.requireNonNull(playerId) + "/matches?mode="
                + resource(modeId) + "&" + page(limit, offset), null)
                .thenApply(obj -> new BackendModels.History(NetJson.array(obj, "items", row -> {
                    JsonObject opponent = NetJson.optionalObject(row, "opponent");
                    return new BackendModels.HistoryEntry(NetJson.uuid(row, "matchId"),
                            NetJson.string(row, "mode"), NetJson.uuid(row, "seasonId"),
                            NetJson.optionalString(row, "result"), NetJson.optionalUuid(row, "winnerId"),
                            opponent == null ? null : new BackendModels.Opponent(
                                    NetJson.uuid(opponent, "playerId"), NetJson.string(opponent, "nickname")),
                            NetJson.optionalInteger(row, "eloBefore"), NetJson.optionalInteger(row, "eloAfter"),
                            NetJson.optionalInteger(row, "eloDelta"), NetJson.optionalInteger(row, "durationSeconds"),
                            NetJson.optionalInstant(row, "startedAt"), NetJson.optionalInstant(row, "finishedAt"),
                            NetJson.optionalString(row, "finishReason"));
                }), NetJson.integer(obj, "limit"), NetJson.integer(obj, "offset")));
    }

    @Override public CompletableFuture<BackendModels.Leaderboard> leaderboard(String modeId, int limit, int offset) {
        return call("GET", "/v1/leaderboards/" + resource(modeId) + "?" + page(limit, offset), null)
                .thenApply(obj -> new BackendModels.Leaderboard(NetJson.string(obj, "modeId"),
                        NetJson.uuid(obj, "seasonId"), NetJson.array(obj, "items", row ->
                                new BackendModels.LeaderboardEntry(NetJson.integer(row, "rank"),
                                        NetJson.uuid(row, "playerId"), NetJson.string(row, "nickname"),
                                        NetJson.integer(row, "elo"), NetJson.integer(row, "matchesPlayed"),
                                        NetJson.integer(row, "wins"), NetJson.integer(row, "losses"),
                                        tier(NetJson.optionalObject(row, "tier")))),
                        NetJson.integer(obj, "limit"), NetJson.integer(obj, "offset")));
    }

    @Override public CompletableFuture<BackendModels.Position> position(String modeId, UUID playerId) {
        return call("GET", "/v1/leaderboards/" + resource(modeId) + "/players/"
                + Objects.requireNonNull(playerId) + "/position", null)
                .thenApply(obj -> new BackendModels.Position(NetJson.string(obj, "modeId"),
                        NetJson.uuid(obj, "seasonId"), NetJson.uuid(obj, "playerId"),
                        NetJson.integer(obj, "position")));
    }

    @Override public CompletableFuture<BackendModels.MatchDetails> match(UUID matchId, String bearer) {
        return call("GET", "/v1/matches/" + Objects.requireNonNull(matchId), Objects.requireNonNull(bearer))
                .thenApply(obj -> new BackendModels.MatchDetails(NetJson.uuid(obj, "matchId"),
                        NetJson.string(obj, "modeId"), NetJson.uuid(obj, "seasonId"),
                        NetJson.string(obj, "status"), NetJson.optionalUuid(obj, "winnerId"),
                        NetJson.optionalUuid(obj, "serverId"), NetJson.optionalString(obj, "finishReason"),
                        NetJson.instant(obj, "createdAt"), NetJson.bool(obj, "testMatch"),
                        NetJson.array(obj, "participants", row -> new BackendModels.MatchParticipant(
                                NetJson.optionalUuid(row, "playerId"), NetJson.optionalString(row, "nickname"),
                                NetJson.optionalBool(row, "synthetic"), NetJson.optionalString(row, "result"),
                                NetJson.optionalInteger(row, "eloBefore"), NetJson.optionalInteger(row, "eloAfter"))),
                        NetJson.optionalInteger(obj, "eloBefore"), NetJson.optionalInteger(obj, "eloAfter"),
                        NetJson.optionalInteger(obj, "eloDelta"), NetJson.optionalInteger(obj, "durationSeconds"),
                        NetJson.optionalInteger(obj, "roundsPlayed"), NetJson.optionalInteger(obj, "scoreA"),
                        NetJson.optionalInteger(obj, "scoreB"), NetJson.optionalInstant(obj, "startedAt"),
                        NetJson.optionalInstant(obj, "finishedAt"),
                        tier(NetJson.optionalObject(obj, "tier")), NetJson.optionalInteger(obj, "calibrationProgress")));
    }

    @Override public CompletableFuture<BackendModels.ConnectPermit> connectPermit(UUID matchId, String bearer) {
        return call("POST", "/v1/matches/" + Objects.requireNonNull(matchId) + "/connect-permit",
                Objects.requireNonNull(bearer)).thenApply(obj ->
                new BackendModels.ConnectPermit(NetJson.uuid(obj, "matchId"), NetJson.uuid(obj, "serverId"),
                        NetJson.uuid(obj, "arenaId"), NetJson.string(obj, "serverAddress"),
                        NetJson.string(obj, "token"), NetJson.integer(obj, "expiresInSeconds")));
    }

    @Override public CompletableFuture<BackendModels.Session> refresh(String bearer) {
        return call("POST", "/v1/sessions/refresh", Objects.requireNonNull(bearer))
                .thenApply(obj -> new BackendModels.Session(NetJson.string(obj, "token"),
                        NetJson.uuid(obj, "player_id"), NetJson.instant(obj, "expires_at"),
                        NetJson.instant(obj, "proof_expires_at")));
    }
}
