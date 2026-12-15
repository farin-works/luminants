package org.luminants.client.net;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

class BackendClientTest {
    private static final UUID ELY = UUID.fromString("88888888-8888-4888-8888-888888888888");
    private static final UUID PLAYER = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final UUID MATCH = UUID.fromString("22222222-2222-4222-8222-222222222222");
    private static final UUID SERVER = UUID.fromString("33333333-3333-4333-8333-333333333333");
    private static final UUID SEASON = UUID.fromString("44444444-4444-4444-8444-444444444444");
    private static final UUID TICKET = UUID.fromString("55555555-5555-4555-8555-555555555555");
    private static final String CHALLENGE = "1234567890123456789012345678901234567890";
    private static final String TOKEN = "backend-session-token-do-not-leak";
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-15T00:00:00Z"), ZoneOffset.UTC);

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> instant = new AtomicReference<>(CLOCK.instant());
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(instant.get(), zone); }
        @Override public Instant instant() { return instant.get(); }
        void at(String value) { instant.set(Instant.parse(value)); }
    }

    private ExecutorService pool;
    private FakeTransport transport;
    private FakeRest rest;
    private BackendClient client;
    private MutableClock clock;
    private final List<String> proofs = new ArrayList<>();

    @BeforeEach void setup() {
        pool = Executors.newFixedThreadPool(3);
        transport = new FakeTransport();
        rest = new FakeRest();
        clock = new MutableClock();
        client = new BackendClient(new BackendModels.Profile("Steve", ELY), transport, rest,
                (serverId, deadline) -> {
                    synchronized (proofs) { proofs.add(serverId); }
                    assertEquals(clock.instant().plusSeconds(30), deadline);
                    return CompletableFuture.completedFuture(null);
                }, pool, clock);
    }

    @AfterEach void tearDown() throws InterruptedException {
        client.shutdown().join();
        pool.shutdown();
        assertTrue(pool.awaitTermination(3, TimeUnit.SECONDS));
    }

    private static JsonObject obj(String json) { return JsonParser.parseString(json).getAsJsonObject(); }

    private static void eventually(BooleanSupplier expectation) {
        long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (System.nanoTime() < limit) {
            if (expectation.getAsBoolean()) return;
            try { Thread.sleep(2); } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                fail("Interrupted while awaiting event");
            }
        }
        fail("Timed out awaiting expected synthetic event");
    }

    private JsonObject expect(String type, int occurrence) {
        eventually(() -> transport.count(type) > occurrence);
        return transport.sent(type).get(occurrence);
    }

    private String requestId(JsonObject envelope) { return envelope.get("requestId").getAsString(); }

    private void respond(JsonObject request, String type, JsonObject data) {
        JsonObject envelope = obj("{\"v\":1,\"type\":\"" + type + "\"}");
        envelope.addProperty("eventId", UUID.randomUUID().toString());
        envelope.addProperty("requestId", requestId(request));
        envelope.add("data", data);
        transport.receive(envelope.toString());
    }

    private void event(String type, String eventId, JsonObject data) {
        JsonObject envelope = obj("{\"v\":1,\"type\":\"" + type + "\"}");
        envelope.addProperty("eventId", eventId);
        envelope.add("data", data);
        transport.receive(envelope.toString());
    }

    private JsonObject queue() {
        return obj("{\"playerId\":\"" + PLAYER + "\",\"modeId\":\"sumo\",\"region\":\"local\","
                + "\"seasonId\":\"" + SEASON + "\",\"elo\":1234,"
                + "\"joinedAt\":\"2026-12-14T01:00:00Z\",\"ticket\":\"" + TICKET + "\"}");
    }

    private JsonObject queue(String modeId) {
        JsonObject entry = queue();
        entry.addProperty("modeId", modeId);
        return entry;
    }

    private JsonObject match(String status, boolean selfAccepted) {
        return obj("{\"matchId\":\"" + MATCH + "\",\"modeId\":\"sumo\","
                + "\"status\":\"" + status + "\",\"serverId\":\"" + SERVER + "\","
                + "\"acceptDeadline\":\"2026-12-15T00:00:15Z\",\"selfAccepted\":" + selfAccepted + "}");
    }

    private JsonObject snapshotData(JsonObject queue, JsonObject match) {
        JsonObject data = obj("{\"playerId\":\"" + PLAYER + "\",\"state\":\"LOBBY_READY\"}");
        data.add("queue", queue);
        data.add("match", match);
        return data;
    }

    private CompletableFuture<ClientSnapshot> authenticated() {
        CompletableFuture<ClientSnapshot> result = client.connect();
        JsonObject challenge = expect("auth.challenge", 0);
        assertEquals("Steve", challenge.getAsJsonObject("data").get("username").getAsString());
        assertFalse(challenge.toString().contains("accessToken"));
        respond(challenge, "auth.challenge", obj("{\"challenge_id\":\"" + CHALLENGE
                + "\",\"server_id\":\"" + CHALLENGE + "\",\"expires_in\":30}"));
        JsonObject verify = expect("auth.verify", 0);
        assertEquals(CHALLENGE, verify.getAsJsonObject("data").get("challengeId").getAsString());
        synchronized (proofs) { assertEquals(List.of(CHALLENGE), proofs); }
        respond(verify, "auth.authenticated", obj("{\"ely_uuid\":\"" + ELY + "\","
                + "\"player\":{\"id\":\"" + PLAYER + "\",\"nickname\":\"Steve\"},"
                + "\"session\":{\"token\":\"" + TOKEN + "\",\"player_id\":\"" + PLAYER + "\","
                + "\"expires_at\":\"2026-12-30T00:00:00Z\","
                + "\"proof_expires_at\":\"2026-12-18T00:00:00Z\"}}"));
        event("session.snapshot", UUID.randomUUID().toString(), snapshotData(null, null));
        return result;
    }

    @Test void challengeProofVerifiesRealElyUuidAndKeepsTokensOutOfSafeSnapshots() {
        ClientSnapshot ready = authenticated().join();
        assertEquals(ClientSnapshot.Connection.READY, ready.connection());
        assertEquals(PLAYER, ready.playerId());
        assertNull(ready.queue());
        assertNull(ready.match());
        assertFalse(ready.toString().contains(TOKEN));
        assertTrue(client.snapshot().toString().contains("READY"));
    }

    @Test void mismatchRefusesAuthenticationBeforeAnySnapshotCanBecomeReady() {
        CompletableFuture<ClientSnapshot> start = client.connect();
        JsonObject challenge = expect("auth.challenge", 0);
        respond(challenge, "auth.challenge", obj("{\"challenge_id\":\"" + CHALLENGE
                + "\",\"server_id\":\"" + CHALLENGE + "\",\"expires_in\":30}"));
        JsonObject verify = expect("auth.verify", 0);
        respond(verify, "auth.authenticated", obj("{\"ely_uuid\":\"77777777-7777-4777-8777-777777777777\","
                + "\"session\":{\"token\":\"" + TOKEN + "\",\"player_id\":\"" + PLAYER + "\","
                + "\"expires_at\":\"2026-12-30T00:00:00Z\","
                + "\"proof_expires_at\":\"2026-12-18T00:00:00Z\"}}"));
        CompletionException failure = assertThrows(CompletionException.class, start::join);
        assertEquals(BackendError.Code.IDENTITY_MISMATCH, ((BackendError) failure.getCause()).code());
        assertEquals(ClientSnapshot.Connection.EXPIRED, client.snapshot().connection());
        assertNull(client.snapshot().playerId());
    }

    @Test void joinOnlyAfterConfirmationAndReconcileFromAuthoritativeSnapshot() {
        authenticated().join();
        CompletableFuture<ClientSnapshot> pending = client.join("sumo", "local");
        JsonObject joined = expect("queue.join", 0);
        assertEquals("sumo", joined.getAsJsonObject("data").get("modeId").getAsString());
        eventually(() -> client.snapshot().isPending());
        assertNull(client.snapshot().queue()); // no optimistic queue
        assertEquals(BackendError.Code.CONFLICT, ((BackendError) assertThrows(
                CompletionException.class, () -> client.join("sumo", "local").join()).getCause()).code());
        respond(joined, "queue.joined", queue());
        JsonObject refresh = expect("session.snapshot", 0);
        respond(refresh, "session.snapshot", snapshotData(queue(), null));
        assertEquals(TICKET, pending.join().queue().ticket());
        assertFalse(client.snapshot().isPending());
        CompletableFuture<ClientSnapshot> leaving = client.leave();
        JsonObject leave = expect("queue.leave", 0);
        respond(leave, "queue.left", obj("{}"));
        JsonObject refreshAfterLeave = expect("session.snapshot", 1);
        respond(refreshAfterLeave, "session.snapshot", snapshotData(null, null));
        assertNull(leaving.join().queue());
        assertNull(client.snapshot().match());
    }

    @Test void durableMatchEventsDedupAndAcceptRepliesOnlyWithSnapshot() {
        authenticated().join();
        event("match.found", "066fdb08-d267-41a0-bdbf-cec76b6cf945",
                obj("{\"matchId\":\"" + MATCH + "\"}"));
        JsonObject refresh = expect("session.snapshot", 0);
        event("match.found", "066fdb08-d267-41a0-bdbf-cec76b6cf945",
                obj("{\"matchId\":\"" + MATCH + "\"}"));
        assertEquals(1, transport.count("session.snapshot"));
        respond(refresh, "session.snapshot", snapshotData(null, match("AWAITING_ACCEPTANCE", false)));
        eventually(() -> client.snapshot().match() != null);
        assertEquals(MATCH, client.snapshot().match().matchId());
        assertTrue(client.snapshot().match().acceptingAt(CLOCK.instant()));
        CompletableFuture<ClientSnapshot> accepting = client.accept(MATCH);
        JsonObject accept = expect("match.accept", 0);
        assertFalse(accepting.isDone());
        respond(accept, "session.snapshot", snapshotData(null, match("WAITING_FOR_PLAYERS", true)));
        assertEquals("WAITING_FOR_PLAYERS", accepting.join().match().status());
        assertTrue(client.snapshot().match().canRequestPermit());
        BackendModels.ConnectPermit permit = client.connectPermit(MATCH).join();
        assertEquals(MATCH, permit.matchId());
        assertEquals("ConnectPermit[REDACTED]", permit.toString());
        assertFalse(client.snapshot().toString().contains("one-use-secret"));
        assertEquals(1, rest.permitCalls);
    }

    @Test void rejectExpiredAcceptanceAndAvoidFabricGameConnection() {
        authenticated().join();
        event("session.snapshot", UUID.randomUUID().toString(), snapshotData(null,
                obj("{\"matchId\":\"" + MATCH + "\",\"modeId\":\"sumo\","
                        + "\"status\":\"AWAITING_ACCEPTANCE\",\"serverId\":null,"
                        + "\"acceptDeadline\":\"2026-12-14T00:00:00Z\",\"selfAccepted\":false}")));
        eventually(() -> client.snapshot().match() != null);
        assertEquals(BackendError.Code.CONFLICT, ((BackendError) assertThrows(CompletionException.class,
                () -> client.accept(MATCH).join()).getCause()).code());
        assertEquals(0, transport.count("match.accept"));
        assertEquals(BackendError.Code.CONFLICT, ((BackendError) assertThrows(CompletionException.class,
                () -> client.connectPermit(MATCH).join()).getCause()).code());
    }

    @Test void errorWithWrongRequestIdIsIgnoredAndDisconnectRequiresExplicitRecovery() {
        authenticated().join();
        CompletableFuture<ClientSnapshot> pending = client.join("sumo", "local");
        JsonObject joined = expect("queue.join", 0);
        JsonObject wrong = obj("{\"v\":1,\"type\":\"queue.joined\",\"requestId\":\"stale-old\",\"data\":"
                + queue() + "}");
        transport.receive(wrong.toString());
        assertNull(client.snapshot().queue());
        assertFalse(pending.isDone());
        event("error", UUID.randomUUID().toString(), obj("{\"code\":\"SESSION_EXPIRED\",\"message\":\"ignored secret backend text\"}"));
        assertEquals(BackendError.Code.SESSION_EXPIRED,
                ((BackendError) assertThrows(CompletionException.class, pending::join).getCause()).code());
        assertEquals(ClientSnapshot.Connection.EXPIRED, client.snapshot().connection());
        assertFalse(client.snapshot().toString().contains("ignored secret backend text"));
        respond(joined, "queue.joined", queue()); // stale generation must not rebuild state
        assertEquals(ClientSnapshot.Connection.EXPIRED, client.snapshot().connection());
        CompletableFuture<ClientSnapshot> relogin = client.reconnect();
        JsonObject challenge = expect("auth.challenge", 1);
        assertNotEquals(requestId(joined), requestId(challenge));
        assertFalse(relogin.isDone()); // no auto queue.join
        assertEquals(1, transport.count("queue.join"));
    }

    @Test void refreshRotatesOnlyWhenProofStillValidAndResumesOnNewSocket() {
        authenticated().join();
        CompletableFuture<ClientSnapshot> resumed = client.refreshAndReconnect();
        JsonObject request = expect("auth.resume", 0);
        assertEquals("new-rotated-session", request.getAsJsonObject("data").get("token").getAsString());
        assertEquals(1, rest.refreshCalls);
        respond(request, "auth.resumed", obj("{\"playerId\":\"" + PLAYER + "\"}"));
        event("session.snapshot", UUID.randomUUID().toString(), snapshotData(null, null));
        assertEquals(ClientSnapshot.Connection.READY, resumed.join().connection());
        assertEquals(0, transport.count("queue.join"));
    }

    @Test void expiredProofNeedsFreshElyChallengeNotRestRefreshOrSilentRejoin() {
        authenticated().join();
        clock.at("2026-12-19T00:00:00Z"); // after proof_expires_at, while other API state cached
        CompletableFuture<ClientSnapshot> next = client.refreshAndReconnect();
        JsonObject challenge = expect("auth.challenge", 1);
        assertEquals(0, rest.refreshCalls);
        assertFalse(next.isDone());
        assertEquals(0, transport.count("auth.resume"));
        assertEquals(0, transport.count("queue.join"));
        assertEquals(ClientSnapshot.Connection.VERIFYING_SESSION, client.snapshot().connection());
    }

    @Test void lossOfSocketRequiresExplicitResumeAndDoesNotRecreateQueue() {
        authenticated().join();
        transport.disconnect().join();
        eventually(() -> client.snapshot().connection() == ClientSnapshot.Connection.DISCONNECTED);
        assertNull(client.snapshot().queue());
        assertEquals(0, transport.count("queue.join"));
        CompletableFuture<ClientSnapshot> connected = client.reconnect();
        JsonObject resume = expect("auth.resume", 0);
        assertEquals(TOKEN, resume.getAsJsonObject("data").get("token").getAsString());
        respond(resume, "auth.resumed", obj("{\"playerId\":\"" + PLAYER + "\"}"));
        event("session.snapshot", UUID.randomUUID().toString(), snapshotData(null, null));
        assertNull(connected.join().queue());
        assertEquals(0, transport.count("queue.join"));
    }

    @Test void closeDuringInFlightProofCannotSendVerifyOrLeakBackendState() {
        client.shutdown().join();
        CompletableFuture<Void> proof = new CompletableFuture<>();
        client = new BackendClient(new BackendModels.Profile("Steve", ELY), transport, rest,
                (serverId, expiresAt) -> proof, pool, clock);
        CompletableFuture<ClientSnapshot> start = client.connect();
        JsonObject challenge = expect("auth.challenge", 0);
        respond(challenge, "auth.challenge", obj("{\"challenge_id\":\"" + CHALLENGE
                + "\",\"server_id\":\"" + CHALLENGE + "\",\"expires_in\":30}"));
        eventually(() -> client.snapshot().connection() == ClientSnapshot.Connection.VERIFYING_SESSION);
        client.shutdown().join();
        proof.complete(null);
        assertThrows(CompletionException.class, start::join);
        assertEquals(0, transport.count("auth.verify"));
        assertEquals(ClientSnapshot.Connection.CLOSED, client.snapshot().connection());
    }

    @Test void rejectedElyJoinNeverReachesAuthVerify() {
        client.shutdown().join();
        client = new BackendClient(new BackendModels.Profile("Steve", ELY), transport, rest,
                (serverId, expiresAt) -> { throw new IllegalStateException("sensitive caller-only cause"); },
                pool, clock);
        CompletableFuture<ClientSnapshot> start = client.connect();
        JsonObject challenge = expect("auth.challenge", 0);
        respond(challenge, "auth.challenge", obj("{\"challenge_id\":\"" + CHALLENGE
                + "\",\"server_id\":\"" + CHALLENGE + "\",\"expires_in\":30}"));
        CompletionException failure = assertThrows(CompletionException.class, start::join);
        assertEquals(BackendError.Code.ELY_PROOF_FAILED, ((BackendError) failure.getCause()).code());
        assertFalse(failure.toString().contains("sensitive caller-only cause"));
        assertEquals(0, transport.count("auth.verify"));
    }

    @Test void fiveOfficialModeIdsHaveIndependentAuthoritativeQueueEntries() {
        authenticated().join();
        String[] modes = {"vanilla_end_game", "sumo", "boxing", "uhc", "pot_nodebuff"};
        for (int i = 0; i < modes.length; i++) {
            CompletableFuture<ClientSnapshot> queued = client.join(modes[i], "local");
            JsonObject join = expect("queue.join", i);
            assertEquals(modes[i], join.getAsJsonObject("data").get("modeId").getAsString());
            assertNull(client.snapshot().queue());
            respond(join, "queue.joined", queue(modes[i]));
            JsonObject resync = expect("session.snapshot", i * 2);
            respond(resync, "session.snapshot", snapshotData(queue(modes[i]), null));
            assertEquals(modes[i], queued.join().queue().modeId());
            CompletableFuture<ClientSnapshot> left = client.leave();
            JsonObject leave = expect("queue.leave", i);
            respond(leave, "queue.left", obj("{}"));
            JsonObject next = expect("session.snapshot", i * 2 + 1);
            respond(next, "session.snapshot", snapshotData(null, null));
            assertNull(left.join().queue());
        }
        assertEquals(5, transport.count("queue.join"));
        assertEquals(5, transport.count("queue.leave"));
    }

    @Test void replacedAuthChallengeCannotInvalidateNewConnection() {
        CompletableFuture<ClientSnapshot> initial = client.connect();
        JsonObject first = expect("auth.challenge", 0);
        CompletableFuture<ClientSnapshot> restarted = client.reconnect();
        JsonObject second = expect("auth.challenge", 1);
        assertNotEquals(requestId(first), requestId(second));
        assertThrows(CompletionException.class, initial::join);
        respond(first, "auth.challenge", obj("{\"challenge_id\":\"" + CHALLENGE
                + "\",\"server_id\":\"" + CHALLENGE + "\",\"expires_in\":30}"));
        assertEquals(ClientSnapshot.Connection.VERIFYING_SESSION, client.snapshot().connection());
        assertEquals(0, transport.count("auth.verify"));
        respond(second, "auth.challenge", obj("{\"challenge_id\":\"" + CHALLENGE
                + "\",\"server_id\":\"" + CHALLENGE + "\",\"expires_in\":30}"));
        JsonObject verify = expect("auth.verify", 0);
        respond(verify, "auth.authenticated", obj("{\"ely_uuid\":\"" + ELY + "\","
                + "\"session\":{\"token\":\"" + TOKEN + "\",\"player_id\":\"" + PLAYER + "\","
                + "\"expires_at\":\"2026-12-30T00:00:00Z\","
                + "\"proof_expires_at\":\"2026-12-18T00:00:00Z\"}}"));
        event("session.snapshot", UUID.randomUUID().toString(), snapshotData(null, null));
        assertEquals(ClientSnapshot.Connection.READY, restarted.join().connection());
    }

    @Test void lateCommandResponseCannotClearPendingActionOnNewSocket() {
        authenticated().join();
        CompletableFuture<ClientSnapshot> oldJoin = client.join("sumo", "local");
        JsonObject obsolete = expect("queue.join", 0);
        CompletableFuture<ClientSnapshot> reconnection = client.reconnect();
        JsonObject resume = expect("auth.resume", 0);
        assertThrows(CompletionException.class, oldJoin::join);
        respond(resume, "auth.resumed", obj("{\"playerId\":\"" + PLAYER + "\"}"));
        event("session.snapshot", UUID.randomUUID().toString(), snapshotData(null, null));
        assertNull(reconnection.join().queue());
        respond(obsolete, "queue.joined", queue());
        assertNull(client.snapshot().queue());
        assertNull(client.snapshot().pendingAction());
        assertEquals(ClientSnapshot.Connection.READY, client.snapshot().connection());
    }

    @Test void durableEventIdIsStillDeduplicatedAfterResumedSocket() {
        authenticated().join();
        String sameDatabaseId = "066fdb08-d267-41a0-bdbf-cec76b6cf945";
        JsonObject onlyMatchId = obj("{\"matchId\":\"" + MATCH + "\"}");
        event("match.found", sameDatabaseId, onlyMatchId);
        JsonObject replay = expect("session.snapshot", 0);
        respond(replay, "session.snapshot", snapshotData(null, null));
        CompletableFuture<ClientSnapshot> recovered = client.reconnect();
        JsonObject resume = expect("auth.resume", 0);
        respond(resume, "auth.resumed", obj("{\"playerId\":\"" + PLAYER + "\"}"));
        event("session.snapshot", UUID.randomUUID().toString(), snapshotData(null, null));
        recovered.join();
        event("match.found", sameDatabaseId, onlyMatchId);
        eventually(() -> !client.snapshot().isPending());
        assertEquals(1, transport.count("session.snapshot"));
        event("match.found", UUID.randomUUID().toString(), onlyMatchId);
        JsonObject trulyNew = expect("session.snapshot", 1);
        respond(trulyNew, "session.snapshot", snapshotData(null, null));
        assertEquals(ClientSnapshot.Connection.READY, client.snapshot().connection());
    }

    private static final class FakeTransport implements ClientTransport {
        private final List<JsonObject> sent = new ArrayList<>();
        private volatile Listener listener;

        @Override public CompletableFuture<Void> connect(Listener newListener) {
            listener = newListener;
            return CompletableFuture.completedFuture(null);
        }

        @Override public CompletableFuture<Void> send(String text) {
            synchronized (sent) { sent.add(JsonParser.parseString(text).getAsJsonObject()); }
            return CompletableFuture.completedFuture(null);
        }

        synchronized int count(String type) { return sent(type).size(); }

        List<JsonObject> sent(String type) {
            synchronized (sent) {
                return sent.stream().filter(item -> type.equals(item.get("type").getAsString())).toList();
            }
        }

        void receive(String text) {
            Listener current = listener;
            if (current != null) current.onMessage(text);
        }

        @Override public CompletableFuture<Void> disconnect() {
            Listener old = listener;
            listener = null;
            if (old != null) old.onDisconnect();
            return CompletableFuture.completedFuture(null);
        }

        @Override public void close() { listener = null; }
    }

    private static final class FakeRest implements RestGateway {
        volatile int permitCalls;
        volatile int refreshCalls;
        volatile CompletableFuture<BackendModels.Session> refreshOverride;

        @Override public CompletableFuture<List<BackendModels.Mode>> modes() {
            return CompletableFuture.completedFuture(List.of(new BackendModels.Mode("sumo", "Sumo", 5, true)));
        }

        @Override public CompletableFuture<BackendModels.Ratings> ratings(UUID id) {
            return CompletableFuture.failedFuture(new UnsupportedOperationException());
        }

        @Override public CompletableFuture<BackendModels.History> history(UUID id, String mode, int limit, int offset) {
            return CompletableFuture.failedFuture(new UnsupportedOperationException());
        }

        @Override public CompletableFuture<BackendModels.Leaderboard> leaderboard(String mode, int limit, int offset) {
            return CompletableFuture.failedFuture(new UnsupportedOperationException());
        }

        @Override public CompletableFuture<BackendModels.Position> position(String mode, UUID id) {
            return CompletableFuture.failedFuture(new UnsupportedOperationException());
        }

        @Override public CompletableFuture<BackendModels.MatchDetails> match(UUID id, String token) {
            return CompletableFuture.failedFuture(new UnsupportedOperationException());
        }

        @Override public CompletableFuture<BackendModels.ConnectPermit> connectPermit(UUID id, String token) {
            assertEquals(TOKEN, token);
            permitCalls++;
            return CompletableFuture.completedFuture(new BackendModels.ConnectPermit(id, SERVER,
                    UUID.fromString("66666666-6666-4666-8666-666666666666"), "play.example.test:25565",
                    "one-use-secret", 24));
        }

        @Override public CompletableFuture<BackendModels.Session> refresh(String token) {
            assertEquals(TOKEN, token);
            refreshCalls++;
            if (refreshOverride != null) return refreshOverride;
            return CompletableFuture.completedFuture(new BackendModels.Session("new-rotated-session", PLAYER,
                    Instant.parse("2026-12-16T00:00:00Z"), Instant.parse("2026-12-18T00:00:00Z")));
        }
    }
}
