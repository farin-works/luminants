package org.luminants.client.match;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class MatchStateTest {
    private static final UUID MATCH = UUID.randomUUID();
    private static final UUID SELF = UUID.randomUUID();
    private static final UUID OTHER = UUID.randomUUID();

    private static JsonObject event(String type, long seq) {
        JsonObject j = new JsonObject();
        j.addProperty("v", 1);
        j.addProperty("type", type);
        j.addProperty("matchId", MATCH.toString());
        j.addProperty("seq", seq);
        j.addProperty("playerAId", OTHER.toString());
        j.addProperty("playerBId", SELF.toString());
        j.addProperty("scoreA", 1);
        j.addProperty("scoreB", 2);
        if (type.equals("state")) j.addProperty("state", "PLAYING");
        if (type.equals("round_finished") || type.equals("finished")) j.addProperty("winnerId", SELF.toString());
        return j;
    }

    private static byte[] bytes(JsonObject j) { return j.toString().getBytes(StandardCharsets.UTF_8); }

    private static MatchState awaiting() {
        var state = new MatchState();
        state.start(MATCH, SELF);
        state.sent();
        return state;
    }

    @Test void serverConfirmationRequiredAndOnlyNewestSequenceApplied() {
        var state = new MatchState();
        assertFalse(state.receive(bytes(event("state", 1))));
        state.start(MATCH, SELF);
        assertFalse(state.receive(bytes(event("state", 1))));
        state.sent();
        assertFalse(state.receive(bytes(event("score_updated", 2))));
        assertFalse(state.snapshot().confirmed());
        assertTrue(state.receive(bytes(event("state", 1))));
        assertTrue(state.snapshot().confirmed());
        assertEquals(SELF, state.snapshot().playerBId());
        assertEquals(2, state.snapshot().scoreB());
        assertTrue(state.receive(bytes(event("score_updated", 4))));
        assertFalse(state.receive(bytes(event("round_finished", 3))));
        assertFalse(state.receive(bytes(event("score_updated", 4))));
        assertEquals(4, state.snapshot().sequence());
    }

    @Test void rejectsForeignMatchOrPlayersAndMalformedScoresWithoutAdvancing() {
        var state = awaiting();
        var wrong = event("state", 5);
        wrong.addProperty("matchId", UUID.randomUUID().toString());
        assertFalse(state.receive(bytes(wrong)));
        wrong = event("state", 5);
        wrong.addProperty("playerBId", UUID.randomUUID().toString());
        assertFalse(state.receive(bytes(wrong)));
        wrong = event("state", 5);
        wrong.addProperty("scoreA", 1.5);
        assertFalse(state.receive(bytes(wrong)));
        wrong = event("state", 5);
        wrong.addProperty("scoreB", -1);
        assertFalse(state.receive(bytes(wrong)));
        assertFalse(state.receive(new byte[]{(byte) 0xff}));
        assertFalse(state.receive(new byte[8193]));
        assertEquals(0, state.snapshot().sequence());
        assertTrue(state.receive(bytes(event("state", 1))));
        wrong = event("score_updated", 3);
        wrong.addProperty("playerAId", UUID.randomUUID().toString());
        assertFalse(state.receive(bytes(wrong)));
        assertEquals(1, state.snapshot().sequence());
    }

    @Test void finishWithoutScoresDoesNotInventThemAndRejectsLateUpdates() {
        var state = awaiting();
        var finish = event("finished", 1);
        finish.remove("scoreA");
        finish.remove("scoreB");
        assertTrue(state.receive(bytes(finish)));
        assertEquals(MatchTransport.Phase.FINISHED, state.snapshot().phase());
        assertNull(state.snapshot().scoreA());
        assertNull(state.snapshot().scoreB());
        assertEquals(SELF, state.snapshot().winnerId());
        assertFalse(state.receive(bytes(event("state", 2))));
        state.clear();
        assertEquals(MatchTransport.Phase.IDLE, state.snapshot().phase());
        assertNull(state.snapshot().matchId());
        assertFalse(state.receive(bytes(event("state", 3))));
    }

    @Test void validatesWinnerAndKeepsLastConfirmedScoreOnDisconnectFinish() {
        var state = awaiting();
        assertTrue(state.receive(bytes(event("state", 1))));
        var finish = event("finished", 2);
        finish.addProperty("winnerId", UUID.randomUUID().toString());
        assertFalse(state.receive(bytes(finish)));
        finish.addProperty("winnerId", OTHER.toString());
        finish.remove("scoreA");
        finish.remove("scoreB");
        assertTrue(state.receive(bytes(finish)));
        assertEquals(1, state.snapshot().scoreA());
        assertEquals(2, state.snapshot().scoreB());
    }
}
