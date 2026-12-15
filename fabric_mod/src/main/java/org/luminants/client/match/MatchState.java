package org.luminants.client.match;

import com.google.gson.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.charset.CodingErrorAction;
import java.util.UUID;

/** The match channel has its own sequence space, unrelated to platform WSS. */
final class MatchState {
    static final int MAX_BYTES = 8192;
    private volatile MatchTransport.Snapshot snapshot = MatchTransport.Snapshot.idle();

    MatchTransport.Snapshot snapshot() { return snapshot; }

    void start(UUID match, UUID player) {
        snapshot = new MatchTransport.Snapshot(MatchTransport.Phase.CONNECTING, match, player,
                null, null, null, null, null, 0);
    }

    void sent() {
        var s = snapshot;
        snapshot = new MatchTransport.Snapshot(MatchTransport.Phase.AWAITING_CONFIRMATION,
                s.matchId(), s.playerId(), null, null, null, null, null, 0);
    }

    void clear() { snapshot = MatchTransport.Snapshot.idle(); }

    void fail() {
        var s = snapshot;
        snapshot = new MatchTransport.Snapshot(MatchTransport.Phase.FAILED, s.matchId(),
                s.playerId(), null, null, null, null, null, s.sequence());
    }

    boolean receive(byte[] bytes) {
        var s = snapshot;
        if (s.phase() != MatchTransport.Phase.AWAITING_CONFIRMATION
                && s.phase() != MatchTransport.Phase.PLAYING) return false;
        if (bytes.length < 1 || bytes.length > MAX_BYTES) return false;
        try {
            String json = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
            JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
            if (integer(obj, "v") != 1 || !s.matchId().equals(uuid(obj, "matchId"))) return false;
            long seq = integer(obj, "seq");
            if (seq <= s.sequence()) return false;
            UUID a = uuid(obj, "playerAId"), b = uuid(obj, "playerBId");
            if (a.equals(b) || !(a.equals(s.playerId()) || b.equals(s.playerId()))) return false;
            if (s.playerAId() != null && (!a.equals(s.playerAId()) || !b.equals(s.playerBId()))) return false;

            String type = string(obj, "type");
            Integer scoreA = s.scoreA(), scoreB = s.scoreB();
            UUID winner = null;
            MatchTransport.Phase phase;
            switch (type) {
                case "state" -> {
                    if (!"PLAYING".equals(string(obj, "state"))) return false;
                    phase = MatchTransport.Phase.PLAYING;
                    scoreA = score(obj, "scoreA"); scoreB = score(obj, "scoreB");
                }
                case "score_updated", "round_finished" -> {
                    if (s.phase() != MatchTransport.Phase.PLAYING) return false;
                    phase = s.phase();
                    scoreA = score(obj, "scoreA"); scoreB = score(obj, "scoreB");
                    if (type.equals("round_finished")) {
                        UUID roundWinner = uuid(obj, "winnerId");
                        if (!roundWinner.equals(a) && !roundWinner.equals(b)) return false;
                    }
                }
                case "finished" -> {
                    phase = MatchTransport.Phase.FINISHED;
                    winner = uuid(obj, "winnerId");
                    if (!winner.equals(a) && !winner.equals(b)) return false;
                    if (obj.has("scoreA") || obj.has("scoreB")) {
                        scoreA = score(obj, "scoreA"); scoreB = score(obj, "scoreB");
                    }
                }
                default -> { return false; }
            }
            snapshot = new MatchTransport.Snapshot(phase, s.matchId(), s.playerId(), a, b,
                    scoreA, scoreB, winner, seq);
            return true;
        } catch (Exception malformed) {
            return false;
        }
    }

    private static String string(JsonObject obj, String key) {
        JsonPrimitive p = obj.getAsJsonPrimitive(key);
        if (p == null || !p.isString()) throw new IllegalArgumentException();
        return p.getAsString();
    }

    private static UUID uuid(JsonObject obj, String key) {
        String raw = string(obj, key);
        UUID uuid = UUID.fromString(raw);
        if (!uuid.toString().equalsIgnoreCase(raw)) throw new IllegalArgumentException();
        return uuid;
    }

    private static long integer(JsonObject obj, String key) {
        JsonPrimitive p = obj.getAsJsonPrimitive(key);
        if (p == null || !p.isNumber()) throw new IllegalArgumentException();
        return p.getAsBigDecimal().longValueExact();
    }

    private static int score(JsonObject obj, String key) {
        long n = integer(obj, key);
        if (n < 0 || n > Integer.MAX_VALUE) throw new IllegalArgumentException();
        return (int)n;
    }
}
