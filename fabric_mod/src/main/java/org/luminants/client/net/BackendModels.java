package org.luminants.client.net;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Typed, immutable OpenAPI projections. Server-calculated Elo/results/tier only. */
public final class BackendModels {
    private BackendModels() { }

    public record Profile(String username, UUID elyUuid) {
        public Profile {
            if (username == null || !username.matches("[A-Za-z0-9_]{1,16}") || elyUuid == null) {
                throw new IllegalArgumentException("Valid Ely.by profile username and UUID required");
            }
        }
    }

    public record Mode(String id, String name, int bestOf, boolean enabled) { }
    public record Tier(String name, int level, Integer cadet, boolean calibrating, boolean luminant) { }
    public record Rating(UUID playerId, String modeId, UUID seasonId, int elo,
                         int matchesPlayed, int wins, int losses, Tier tier) { }
    public record Ratings(UUID seasonId, List<Rating> items) {
        public Ratings { items = List.copyOf(items); }
    }

    public record Opponent(UUID playerId, String nickname) { }
    public record HistoryEntry(UUID matchId, String mode, UUID seasonId, String result,
                               UUID winnerId, Opponent opponent, Integer eloBefore,
                               Integer eloAfter, Integer eloDelta, Integer durationSeconds,
                               Instant startedAt, Instant finishedAt, String finishReason) { }
    public record History(List<HistoryEntry> items, int limit, int offset) {
        public History { items = List.copyOf(items); }
    }

    public record LeaderboardEntry(int rank, UUID playerId, String nickname, int elo,
                                   int matchesPlayed, int wins, int losses, Tier tier) { }
    public record Leaderboard(String modeId, UUID seasonId, List<LeaderboardEntry> items,
                              int limit, int offset) {
        public Leaderboard { items = List.copyOf(items); }
    }

    public record Position(String modeId, UUID seasonId, UUID playerId, int position) { }
    public record MatchParticipant(UUID playerId, String nickname, Boolean synthetic,
                                   String result, Integer eloBefore, Integer eloAfter) { }
    public record MatchDetails(UUID matchId, String modeId, UUID seasonId, String status,
                               UUID winnerId, UUID serverId, String finishReason, Instant createdAt,
                               boolean testMatch, List<MatchParticipant> participants,
                               Integer eloBefore, Integer eloAfter, Integer eloDelta,
                               Integer durationSeconds, Integer roundsPlayed, Integer scoreA,
                               Integer scoreB, Instant startedAt, Instant finishedAt,
                               Tier tier, Integer calibrationProgress) {
        public MatchDetails { participants = List.copyOf(participants); }
    }

    /** One-use bearer sent only through a separate Minecraft connection exchange. */
    public static final class ConnectPermit {
        private final UUID matchId, serverId, arenaId;
        private final String serverAddress;
        private final String token;
        private final int expiresInSeconds;

        public ConnectPermit(UUID matchId, UUID serverId, UUID arenaId,
                             String serverAddress, String token, int expiresInSeconds) {
            if (matchId == null || serverId == null || arenaId == null
                    || serverAddress == null || serverAddress.isBlank()
                    || token == null || token.isBlank()
                    || expiresInSeconds < 1 || expiresInSeconds > 30) {
                throw new IllegalArgumentException("Invalid connection permit");
            }
            this.matchId = matchId;
            this.serverId = serverId;
            this.arenaId = arenaId;
            this.serverAddress = serverAddress;
            this.token = token;
            this.expiresInSeconds = expiresInSeconds;
        }

        public UUID matchId() { return matchId; }
        public UUID serverId() { return serverId; }
        public UUID arenaId() { return arenaId; }
        public String serverAddress() { return serverAddress; }
        /** Explicit secret handoff. Never log, render, put in URL or persist. */
        public String token() { return token; }
        public int expiresInSeconds() { return expiresInSeconds; }
        @Override public String toString() { return "ConnectPermit[REDACTED]"; }
    }

    /** Backend token is held only in the networking layer, never in ClientSnapshot. */
    public static final class Session {
        private final String token;
        private final UUID playerId;
        private final Instant expiresAt;
        private final Instant proofExpiresAt;

        public Session(String token, UUID playerId, Instant expiresAt, Instant proofExpiresAt) {
            if (token == null || token.isBlank() || playerId == null
                    || expiresAt == null || proofExpiresAt == null) {
                throw new IllegalArgumentException("Incomplete server session");
            }
            this.token = token;
            this.playerId = playerId;
            this.expiresAt = expiresAt;
            this.proofExpiresAt = proofExpiresAt;
        }

        /** Secret available strictly to REST/realtime authenticated transport. */
        public String token() { return token; }
        public UUID playerId() { return playerId; }
        public Instant expiresAt() { return expiresAt; }
        public Instant proofExpiresAt() { return proofExpiresAt; }
        public boolean validAt(Instant now) {
            return now.isBefore(expiresAt) && now.isBefore(proofExpiresAt);
        }
        @Override public String toString() { return "Session[REDACTED]"; }
    }
}
