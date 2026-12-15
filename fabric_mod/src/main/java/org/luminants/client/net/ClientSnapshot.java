package org.luminants.client.net;

import java.time.Instant;
import java.util.UUID;

/** Immutable, redacted projection for render/screen code. Never stores bearer or permit tokens. */
public record ClientSnapshot(Connection connection, UUID playerId, Queue queue, Match match,
                             String pendingAction, Failure failure, String lastEvent,
                             UUID lastEventMatchId, long revision) {
    public enum Connection { DISCONNECTED, CONNECTING, VERIFYING_SESSION, READY, EXPIRED, CLOSED }

    /** Null means no confirmed queue entry, never infer queued from a click. */
    public record Queue(UUID ticket, String modeId, String region, UUID seasonId,
                        Integer elo, Instant joinedAt) { }

    /** Null means no active authoritative match. No opponent name is guessed. */
    public record Match(UUID matchId, String modeId, String status, UUID serverId,
                        Instant acceptDeadline, boolean selfAccepted) {
        public boolean acceptingAt(Instant now) {
            return "AWAITING_ACCEPTANCE".equals(status) && acceptDeadline != null
                    && now.isBefore(acceptDeadline) && !selfAccepted;
        }

        public boolean canRequestPermit() { return "WAITING_FOR_PLAYERS".equals(status); }
    }

    public record Failure(String code, String message, boolean recoverable) { }

    public static ClientSnapshot disconnected() {
        return new ClientSnapshot(Connection.DISCONNECTED, null, null, null, null, null, null, null, 0);
    }

    public boolean isPending() { return pendingAction != null; }
}
