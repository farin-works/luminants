package org.luminants.client.net;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** Injectable async OpenAPI surface for production HttpClient or synthetic tests. */
public interface RestGateway {
    CompletableFuture<List<BackendModels.Mode>> modes();
    CompletableFuture<BackendModels.Ratings> ratings(UUID playerId);
    CompletableFuture<BackendModels.History> history(UUID playerId, String modeId, int limit, int offset);
    CompletableFuture<BackendModels.Leaderboard> leaderboard(String modeId, int limit, int offset);
    CompletableFuture<BackendModels.Position> position(String modeId, UUID playerId);
    CompletableFuture<BackendModels.MatchDetails> match(UUID matchId, String bearer);
    CompletableFuture<BackendModels.ConnectPermit> connectPermit(UUID matchId, String bearer);
    CompletableFuture<BackendModels.Session> refresh(String bearer);
}
