package org.luminants.client.net;

import com.google.gson.JsonObject;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Backend-owned queue/match domain and async realtime orchestration.
 *
 * <p>All mutable state runs in one serial executor (provided worker executor is
 * wrapped for ordering). Screen reads only {@link #snapshot()}, an immutable
 * redacted value. No socket/REST work is executed on the render thread; do not
 * pass a direct/inline executor in production. No implicit re-queue on reconnect.
 *
 * <p>The injected proof callback performs Ely.by session/join with the caller's
 * credential and selected profile. The backend receives only the challenge ID.
 * Neither credential nor backend tokens appear in {@link ClientSnapshot}.
 */
public final class BackendClient implements AutoCloseable {
    @FunctionalInterface
    public interface ProofCallback {
        /** Complete after Ely.by session/join succeeds. Never return or log accessToken. */
        java.util.concurrent.CompletionStage<Void> join(String serverId, Instant expiresAt);
    }

    private static final int MAX_MESSAGE = 16 * 1024;
    private static final int MAX_PENDING = 64;
    private static final int MAX_EVENTS = 256;
    private static final int MAX_PENDING_SECONDS = 10;

    private record Pending(String expected, long sequence, CompletableFuture<JsonObject> response) { }

    private final BackendModels.Profile profile;
    private final ClientTransport transport;
    private final RestGateway rest;
    private final ProofCallback elyProof;
    private final SerialExecutor worker;
    private final Clock clock;
    private final AtomicReference<ClientSnapshot> latest = new AtomicReference<>(ClientSnapshot.disconnected());
    private final Map<String, Pending> pending = new HashMap<>();
    private final Set<String> seenEventIds = new HashSet<>();
    private final ArrayDeque<String> seenOrder = new ArrayDeque<>();

    private BackendModels.Session session; // private secret, never exposed to snapshot
    private CompletableFuture<ClientSnapshot> startup;
    private CompletableFuture<ClientSnapshot> snapshotInFlight;
    private String pendingAction;
    private long socketGeneration;
    private long requestSequence;
    private long lastSnapshotSequence;
    private boolean authenticated;
    private volatile boolean closed;

    public BackendClient(BackendModels.Profile profile, ClientTransport transport, RestGateway rest,
                         ProofCallback elyProof, Executor backgroundExecutor, Clock clock) {
        this.profile = Objects.requireNonNull(profile);
        this.transport = Objects.requireNonNull(transport);
        this.rest = Objects.requireNonNull(rest);
        this.elyProof = Objects.requireNonNull(elyProof);
        this.worker = new SerialExecutor(Objects.requireNonNull(backgroundExecutor));
        this.clock = Objects.requireNonNull(clock);
    }

    public ClientSnapshot snapshot() { return latest.get(); }

    /** Establish a new socket and authenticate; complete only on server session.snapshot. */
    public CompletableFuture<ClientSnapshot> connect() { return open(false, false); }

    /** Explicit reconnect/resume; if proof has expired, use a new Ely.by challenge. */
    public CompletableFuture<ClientSnapshot> resume() { return open(true, false); }

    /** Explicit recovery after error, without silently rejoining an old queue. */
    public CompletableFuture<ClientSnapshot> reconnect() { return open(true, false); }

    /** Rotate an unexpired session, then resume on a NEW socket; otherwise re-proof. */
    public CompletableFuture<ClientSnapshot> refreshAndReconnect() {
        CompletableFuture<ClientSnapshot> result = new CompletableFuture<>();
        worker.execute(() -> {
            if (closed) { result.completeExceptionally(new BackendError(BackendError.Code.CLOSED)); return; }
            if (session == null || !session.validAt(clock.instant())) {
                begin(true, true, result); // proof deadline cannot be extended by refresh
                return;
            }
            String bearer = session.token();
            BackendModels.Session sourceSession = session;
            // Refresh invalidates the old bearer in PostgreSQL immediately.
            // Retire its socket FIRST: otherwise gateway event polling may send
            // SESSION_EXPIRED while the successful HTTP refresh is in flight,
            // causing the old socket to invalidate the newly rotated session.
            long startedGeneration = ++socketGeneration;
            authenticated = false;
            abortPending(new BackendError(BackendError.Code.OFFLINE));
            snapshotInFlight = null;
            pendingAction = null;
            setConnection(ClientSnapshot.Connection.CONNECTING, null);
            CompletableFuture<BackendModels.Session> refreshed;
            try {
                refreshed = transport.disconnect().handle((ok, failure) -> null)
                        .thenCompose(unused -> rest.refresh(bearer));
            }
            catch (RuntimeException unexpected) {
                failConnection(error(unexpected));
                result.completeExceptionally(error(unexpected));
                return;
            }
            refreshed.whenComplete((next, failure) -> worker.execute(() -> {
                if (closed) { result.completeExceptionally(new BackendError(BackendError.Code.CLOSED)); return; }
                if (startedGeneration != socketGeneration || session != sourceSession) {
                    result.completeExceptionally(new BackendError(BackendError.Code.OFFLINE));
                    return; // stale REST refresh may not steal ownership of a new connection
                }
                if (failure != null) {
                    BackendError reason = error(failure);
                    if (reason.code() == BackendError.Code.SESSION_EXPIRED) session = null;
                    failConnection(reason);
                    result.completeExceptionally(reason);
                    return;
                }
                if (next == null || !session.playerId().equals(next.playerId())
                        || !next.validAt(clock.instant())
                        || next.proofExpiresAt().isAfter(session.proofExpiresAt())) {
                    BackendError reason = new BackendError(BackendError.Code.SESSION_EXPIRED);
                    session = null;
                    failConnection(reason);
                    result.completeExceptionally(reason);
                    return;
                }
                session = next;
                begin(true, false, result);
            }));
        });
        return result;
    }

    /** Request an authoritative replay; never derive queued state from a button click. */
    public CompletableFuture<ClientSnapshot> requestSnapshot() {
        return schedule(() -> authoritativeSnapshot());
    }

    public CompletableFuture<ClientSnapshot> join(String modeId, String region) {
        if (modeId == null || !modeId.matches("[a-z0-9_]{1,64}")
                || region == null || !region.matches("[a-zA-Z0-9_-]{1,64}")) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Invalid mode or region"));
        }
        JsonObject payload = new JsonObject();
        payload.addProperty("modeId", modeId);
        payload.addProperty("region", region);
        return command("queue.join", "queue.joined", payload, null);
    }

    public CompletableFuture<ClientSnapshot> leave() {
        return command("queue.leave", "queue.left", new JsonObject(), null);
    }

    public CompletableFuture<ClientSnapshot> accept(UUID matchId) {
        return command("match.accept", "session.snapshot", matchIdData(matchId), matchId);
    }

    public CompletableFuture<ClientSnapshot> decline(UUID matchId) {
        return command("match.decline", "session.snapshot", matchIdData(matchId), matchId);
    }

    /** Connection data is returned explicitly. No game transport is created here. */
    public CompletableFuture<BackendModels.ConnectPermit> connectPermit(UUID matchId) {
        return schedule(() -> {
            checkReady();
            long issuedGeneration = socketGeneration;
            ClientSnapshot.Match match = latest.get().match();
            if (match == null || !match.matchId().equals(matchId) || !match.canRequestPermit()) {
                throw new BackendError(BackendError.Code.CONFLICT);
            }
            String bearer = activeBearer();
            CompletableFuture<BackendModels.ConnectPermit> result = new CompletableFuture<>();
            rest.connectPermit(matchId, bearer).whenComplete((permit, failure) -> worker.execute(() -> {
                if (failure != null) {
                    result.completeExceptionally(error(failure));
                    return;
                }
                ClientSnapshot.Match current = latest.get().match();
                if (closed || issuedGeneration != socketGeneration || current == null
                        || !matchId.equals(current.matchId()) || !current.canRequestPermit()) {
                    result.completeExceptionally(new BackendError(BackendError.Code.CONFLICT));
                } else if (permit == null || !matchId.equals(permit.matchId())) {
                    result.completeExceptionally(NetJson.invalid());
                } else {
                    result.complete(permit);
                }
            }));
            return result;
        });
    }

    public CompletableFuture<List<BackendModels.Mode>> modes() { return rest.modes(); }
    public CompletableFuture<BackendModels.Ratings> ratings(UUID playerId) { return rest.ratings(playerId); }
    public CompletableFuture<BackendModels.History> history(UUID playerId, String modeId, int limit, int offset) {
        return rest.history(playerId, modeId, limit, offset);
    }
    public CompletableFuture<BackendModels.Leaderboard> leaderboard(String modeId, int limit, int offset) {
        return rest.leaderboard(modeId, limit, offset);
    }
    public CompletableFuture<BackendModels.Position> position(String modeId, UUID playerId) {
        return rest.position(modeId, playerId);
    }
    public CompletableFuture<BackendModels.MatchDetails> match(UUID matchId) {
        return schedule(() -> rest.match(Objects.requireNonNull(matchId), activeBearer()));
    }

    private static JsonObject matchIdData(UUID id) {
        JsonObject payload = new JsonObject();
        payload.addProperty("matchId", Objects.requireNonNull(id).toString());
        return payload;
    }

    private CompletableFuture<ClientSnapshot> open(boolean replaceSocket, boolean forceProof) {
        CompletableFuture<ClientSnapshot> result = new CompletableFuture<>();
        worker.execute(() -> {
            if (closed) { result.completeExceptionally(new BackendError(BackendError.Code.CLOSED)); return; }
            if (!replaceSocket && latest.get().connection() == ClientSnapshot.Connection.READY) {
                result.complete(latest.get());
                return;
            }
            if (!replaceSocket && startup != null && !startup.isDone()) {
                startup.whenComplete((value, failure) -> complete(result, value, failure));
                return;
            }
            begin(replaceSocket, forceProof, result);
        });
        return result;
    }

    private void begin(boolean replaceSocket, boolean forceProof, CompletableFuture<ClientSnapshot> result) {
        if (closed) { result.completeExceptionally(new BackendError(BackendError.Code.CLOSED)); return; }
        if (startup != null && !startup.isDone() && startup != result) {
            // Replacing an in-flight login must complete its caller NOW, not after
            // a 25-second timeout that could expire the replacement challenge.
            startup.completeExceptionally(new BackendError(BackendError.Code.OFFLINE));
        }
        long generation = ++socketGeneration;
        authenticated = false;
        abortPending(new BackendError(BackendError.Code.OFFLINE));
        snapshotInFlight = null;
        pendingAction = null;
        lastSnapshotSequence = 0;
        // Durable match event UUIDs survive reconnect. Go replays events from
        // its stream cursor; only a new BackendClient instance resets the bounded
        // dedup window (MAX_EVENTS). A fresh snapshot still reconciles state.
        startup = result;
        set(new ClientSnapshot(ClientSnapshot.Connection.CONNECTING, null, null, null,
                null, null, null, null, latest.get().revision() + 1));
        CompletableFuture<Void> disconnected = replaceSocket
                ? transport.disconnect() : CompletableFuture.completedFuture(null);
        disconnected.handle((ok, ignored) -> null).thenCompose(ignored ->
                transport.connect(new ClientTransport.Listener() {
                    @Override public void onMessage(String value) {
                        if (closed) return;
                        worker.execute(() -> {
                            if (!closed && generation == socketGeneration) receive(value);
                        });
                    }
                    @Override public void onDisconnect() {
                        if (closed) return;
                        worker.execute(() -> {
                            if (!closed && generation == socketGeneration) disconnected();
                        });
                    }
                })).whenComplete((ignored, failure) -> worker.execute(() -> {
                    if (closed || generation != socketGeneration) return;
                    if (failure != null) { failConnection(new BackendError(BackendError.Code.OFFLINE)); return; }
                    boolean resumeSession = !forceProof && session != null && session.validAt(clock.instant());
                    if (resumeSession) beginResume();
                    else beginChallenge();
                }));
        result.orTimeout(55, TimeUnit.SECONDS).whenComplete((ok, failure) -> worker.execute(() -> {
            if (failure != null && generation == socketGeneration && !closed && startup == result) {
                failConnection(new BackendError(BackendError.Code.TIMEOUT));
            }
        }));
    }

    private void beginChallenge() {
        authenticated = false;
        session = null;
        long currentGeneration = socketGeneration;
        setConnection(ClientSnapshot.Connection.VERIFYING_SESSION, null);
        JsonObject payload = new JsonObject();
        payload.addProperty("username", profile.username());
        request("auth.challenge", "auth.challenge", payload).whenComplete((data, failure) -> worker.execute(() -> {
            if (closed || currentGeneration != socketGeneration) return;
            if (failure != null) { failConnection(error(failure)); return; }
            try {
                String challengeId = NetJson.string(data, "challenge_id");
                String serverId = NetJson.string(data, "server_id");
                int expiresIn = NetJson.integer(data, "expires_in");
                if (!challengeId.matches("[0-9a-f]{40}") || !serverId.equals(challengeId)
                        || expiresIn < 1 || expiresIn > 120) throw NetJson.invalid();
                long gen = socketGeneration;
                Instant challengeDeadline = clock.instant().plusSeconds(expiresIn);
                java.util.concurrent.CompletionStage<Void> joined;
                try { joined = Objects.requireNonNull(elyProof.join(serverId, challengeDeadline)); }
                catch (RuntimeException proofFailure) {
                    failConnection(new BackendError(BackendError.Code.ELY_PROOF_FAILED));
                    return;
                }
                joined.whenComplete((unused, proofFailure) -> worker.execute(() -> {
                            if (closed || gen != socketGeneration) return;
                            if (proofFailure != null || !clock.instant().isBefore(challengeDeadline)) {
                                failConnection(new BackendError(BackendError.Code.ELY_PROOF_FAILED));
                                return;
                            }
                            JsonObject verify = new JsonObject();
                            verify.addProperty("challengeId", challengeId);
                            request("auth.verify", "auth.authenticated", verify)
                                    .whenComplete((authenticatedData, authFailure) -> worker.execute(() -> {
                                        if (closed || gen != socketGeneration) return;
                                        if (authFailure != null) { failConnection(error(authFailure)); return; }
                                        // Authentication is applied synchronously on receipt,
                                        // before the gateway's following unsolicited snapshot.
                                    }));
                        }));
            } catch (RuntimeException malformed) { failConnection(error(malformed)); }
        }));
    }

    private void beginResume() {
        long currentGeneration = socketGeneration;
        setConnection(ClientSnapshot.Connection.VERIFYING_SESSION, null);
        JsonObject payload = new JsonObject();
        payload.addProperty("token", session.token());
        request("auth.resume", "auth.resumed", payload).whenComplete((data, failure) -> worker.execute(() -> {
            if (closed || currentGeneration != socketGeneration) return;
            if (failure != null) {
                BackendError reason = error(failure);
                if (reason.code() == BackendError.Code.REQUEST_FAILED
                        || reason.code() == BackendError.Code.AUTH_REJECTED
                        || reason.code() == BackendError.Code.SESSION_EXPIRED) {
                    // The gateway intentionally returns generic REQUEST_FAILED for a
                    // rejected resume. Discard that bearer so an invalidated or
                    // rotated token cannot trap every reconnect in the same loop.
                    // A fresh Ely.by challenge must use a new unauthenticated socket.
                    session = null;
                    begin(true, true, startup);
                } else {
                    failConnection(reason);
                }
                return;
            }
            try {
                UUID id = NetJson.uuid(data, "playerId");
                if (!id.equals(session.playerId())) throw NetJson.invalid();
                // Go gateway follows auth.resumed with an unsolicited session.snapshot.
            } catch (RuntimeException malformed) { failConnection(error(malformed)); }
        }));
    }

    private void authenticate(JsonObject data) {
        try {
            UUID verified = NetJson.uuid(data, "ely_uuid");
            if (!profile.elyUuid().equals(verified)) {
                failConnection(new BackendError(BackendError.Code.IDENTITY_MISMATCH));
                return;
            }
            JsonObject sessionData = NetJson.object(data, "session");
            BackendModels.Session received = new BackendModels.Session(
                    NetJson.string(sessionData, "token"), NetJson.uuid(sessionData, "player_id"),
                    NetJson.instant(sessionData, "expires_at"),
                    NetJson.instant(sessionData, "proof_expires_at"));
            if (!received.validAt(clock.instant())) throw new BackendError(BackendError.Code.SESSION_EXPIRED);
            session = received;
            authenticated = true;
        } catch (RuntimeException malformed) { failConnection(error(malformed)); }
    }

    private CompletableFuture<ClientSnapshot> command(String type, String response, JsonObject data, UUID matchId) {
        return schedule(() -> {
            checkReady();
            if (pendingAction != null) throw new BackendError(BackendError.Code.CONFLICT);
            ClientSnapshot current = latest.get();
            if ("queue.join".equals(type) && (current.queue() != null || current.match() != null)
                    || "queue.leave".equals(type) && current.queue() == null) {
                throw new BackendError(BackendError.Code.CONFLICT);
            }
            if (matchId != null) {
                ClientSnapshot.Match match = current.match();
                if (match == null || !matchId.equals(match.matchId())
                        || !"AWAITING_ACCEPTANCE".equals(match.status())
                        || match.selfAccepted() || match.acceptDeadline() == null
                        || !clock.instant().isBefore(match.acceptDeadline())) {
                    throw new BackendError(BackendError.Code.CONFLICT);
                }
            }
            pendingAction = type;
            setPending(type);
            long commandGeneration = socketGeneration;
            CompletableFuture<ClientSnapshot> result = new CompletableFuture<>();
            request(type, response, data).whenComplete((value, failure) -> worker.execute(() -> {
                if (closed) { result.completeExceptionally(new BackendError(BackendError.Code.CLOSED)); return; }
                if (commandGeneration != socketGeneration) {
                    // Preserve server's SESSION_EXPIRED error when a connection
                    // generation changes as a direct consequence of that error.
                    result.completeExceptionally(failure == null
                            ? new BackendError(BackendError.Code.OFFLINE) : error(failure));
                    return;
                }
                if (failure != null) {
                    BackendError safe = error(failure);
                    pendingAction = null;
                    setFailure(safe, latest.get().connection());
                    result.completeExceptionally(safe);
                    // A rejected command may have raced with a match transition.
                    if (safe.code() != BackendError.Code.SESSION_EXPIRED && authenticated) authoritativeSnapshot(true);
                    return;
                }
                // match.accept/decline directly return the authoritative snapshot.
                CompletableFuture<ClientSnapshot> resynced = "session.snapshot".equals(response)
                        ? CompletableFuture.completedFuture(latest.get()) : authoritativeSnapshot(true);
                resynced.whenComplete((snap, snapshotFailure) -> worker.execute(() -> {
                    if (closed || commandGeneration != socketGeneration) {
                        result.completeExceptionally(new BackendError(BackendError.Code.OFFLINE));
                        return;
                    }
                    pendingAction = null;
                    if (snapshotFailure != null) {
                        BackendError safe = error(snapshotFailure);
                        setFailure(safe, latest.get().connection());
                        result.completeExceptionally(safe);
                    } else {
                        setPending(null);
                        result.complete(latest.get());
                    }
                }));
            }));
            return result;
        });
    }

    private CompletableFuture<ClientSnapshot> authoritativeSnapshot() {
        return authoritativeSnapshot(false);
    }

    /** A confirmed mutation must be reconciled by a request issued AFTER its ACK.
     * An older poll snapshot may still be in flight and must not satisfy this call. */
    private CompletableFuture<ClientSnapshot> authoritativeSnapshot(boolean fresh) {
        checkReady();
        if (!fresh && snapshotInFlight != null && !snapshotInFlight.isDone()) return snapshotInFlight;
        CompletableFuture<ClientSnapshot> next = new CompletableFuture<>();
        snapshotInFlight = next;
        request("session.snapshot", "session.snapshot", new JsonObject())
                .whenComplete((response, failure) -> worker.execute(() -> {
                    if (failure != null) next.completeExceptionally(error(failure));
                    else next.complete(latest.get());
                    if (snapshotInFlight == next) snapshotInFlight = null;
                }));
        return next;
    }

    private CompletableFuture<JsonObject> request(String type, String expected, JsonObject data) {
        if (closed) return CompletableFuture.failedFuture(new BackendError(BackendError.Code.CLOSED));
        if (pending.size() >= MAX_PENDING) return CompletableFuture.failedFuture(new BackendError(BackendError.Code.RATE_LIMITED));
        String id = Long.toUnsignedString(socketGeneration, 36) + "-" + Long.toUnsignedString(++requestSequence, 36);
        JsonObject envelope = new JsonObject();
        envelope.addProperty("v", 1);
        envelope.addProperty("type", type);
        envelope.addProperty("requestId", id);
        envelope.add("data", data);
        String raw = envelope.toString();
        if (raw.getBytes(StandardCharsets.UTF_8).length > MAX_MESSAGE) {
            return CompletableFuture.failedFuture(new BackendError(BackendError.Code.INVALID_MESSAGE));
        }
        CompletableFuture<JsonObject> result = new CompletableFuture<>();
        pending.put(id, new Pending(expected, requestSequence, result));
        result.orTimeout(MAX_PENDING_SECONDS, TimeUnit.SECONDS).whenComplete((value, failure) -> worker.execute(() -> {
            pending.remove(id);
        }));
        transport.send(raw).whenComplete((ignored, failure) -> worker.execute(() -> {
            if (failure != null) {
                Pending removed = pending.remove(id);
                if (removed != null) removed.response().completeExceptionally(new BackendError(BackendError.Code.OFFLINE));
            }
        }));
        return result;
    }

    private void receive(String raw) {
        try {
            if (raw == null || raw.getBytes(StandardCharsets.UTF_8).length > MAX_MESSAGE) throw NetJson.invalid();
            JsonObject envelope = NetJson.parse(raw);
            if (NetJson.integer(envelope, "v") != 1) throw NetJson.invalid();
            String type = NetJson.string(envelope, "type");
            String id = NetJson.optionalString(envelope, "requestId");
            if (type.length() > 64 || type.isBlank() || id != null && id.length() > 128) throw NetJson.invalid();
            JsonObject data = NetJson.object(envelope, "data");
            Pending request = id == null ? null : pending.get(id);
            if (id != null && request == null) return; // late/old correlated response; never regress state
            if (id == null && !rememberEvent(NetJson.optionalString(envelope, "eventId"))) return;
            if ("error".equals(type)) {
                BackendError failure = BackendError.websocket(NetJson.string(data, "code"));
                if (request != null) {
                    pending.remove(id);
                    request.response().completeExceptionally(failure);
                }
                if (failure.code() == BackendError.Code.SESSION_EXPIRED) {
                    failConnection(failure);
                } else {
                    setFailure(failure, latest.get().connection());
                }
                return;
            }
            // The Go gateway sends auth response and then the unsolicited snapshot
            // back-to-back. Establish identity *in the read order* before that
            // snapshot; asynchronous CompletableFuture callbacks run afterwards.
            if (request != null && "auth.authenticated".equals(type)
                    && "auth.authenticated".equals(request.expected())) {
                authenticate(data);
                if (!authenticated) return;
            }
            if (request != null && "auth.resumed".equals(type)
                    && "auth.resumed".equals(request.expected())) {
                if (session == null || !session.validAt(clock.instant())
                        || !session.playerId().equals(NetJson.uuid(data, "playerId"))) throw NetJson.invalid();
                authenticated = true;
            }
            if ("session.snapshot".equals(type) && authenticated
                    && (id == null || request.sequence() >= lastSnapshotSequence)) {
                applySnapshot(data);
                lastSnapshotSequence = id == null ? requestSequence : request.sequence();
            } else if (type.startsWith("match.") && id == null && authenticated) {
                // Durable events contain only matchId; never invent scores/outcomes.
                UUID matchEventId = NetJson.uuid(data, "matchId");
                set(new ClientSnapshot(latest.get().connection(), latest.get().playerId(), latest.get().queue(),
                        latest.get().match(), pendingAction, null, type, matchEventId, latest.get().revision() + 1));
                if (latest.get().connection() == ClientSnapshot.Connection.READY) authoritativeSnapshot();
            }
            if (request != null) {
                if (!request.expected().equals(type)) throw NetJson.invalid();
                pending.remove(id);
                request.response().complete(data);
            }
        } catch (RuntimeException malformed) {
            failConnection(new BackendError(BackendError.Code.PROTOCOL_ERROR));
        }
    }

    private boolean rememberEvent(String eventId) {
        if (eventId == null) return true;
        if (!seenEventIds.add(eventId)) return false;
        seenOrder.addLast(eventId);
        if (seenOrder.size() > MAX_EVENTS) seenEventIds.remove(seenOrder.removeFirst());
        return true;
    }

    private void applySnapshot(JsonObject data) {
        UUID playerId = NetJson.uuid(data, "playerId");
        if (session == null || !session.playerId().equals(playerId)) throw NetJson.invalid();
        JsonObject queueData = NetJson.optionalObject(data, "queue");
        ClientSnapshot.Queue queue = queueData == null ? null : new ClientSnapshot.Queue(
                NetJson.uuid(queueData, "ticket"), NetJson.string(queueData, "modeId"),
                NetJson.string(queueData, "region"), NetJson.uuid(queueData, "seasonId"),
                NetJson.integer(queueData, "elo"), NetJson.instant(queueData, "joinedAt"));
        JsonObject matchData = NetJson.optionalObject(data, "match");
        ClientSnapshot.Match match = matchData == null ? null : new ClientSnapshot.Match(
                NetJson.uuid(matchData, "matchId"), NetJson.string(matchData, "modeId"),
                NetJson.string(matchData, "status"), NetJson.optionalUuid(matchData, "serverId"),
                NetJson.optionalInstant(matchData, "acceptDeadline"), NetJson.bool(matchData, "selfAccepted"));
        // Do not look at data.state: the Go gateway always emits LOBBY_READY.
        set(new ClientSnapshot(ClientSnapshot.Connection.READY, playerId, queue, match,
                pendingAction, null, latest.get().lastEvent(), latest.get().lastEventMatchId(), latest.get().revision() + 1));
        if (startup != null && !startup.isDone()) startup.complete(latest.get());
    }

    private String activeBearer() {
        checkReady();
        if (session == null || !session.validAt(clock.instant())) {
            throw new BackendError(BackendError.Code.SESSION_EXPIRED);
        }
        return session.token();
    }

    private void checkReady() {
        if (closed) throw new BackendError(BackendError.Code.CLOSED);
        if (latest.get().connection() != ClientSnapshot.Connection.READY || !authenticated) {
            throw new BackendError(BackendError.Code.OFFLINE);
        }
        activeSessionCheck();
    }

    private void activeSessionCheck() {
        if (session == null || !session.validAt(clock.instant())) {
            BackendError expiry = new BackendError(BackendError.Code.SESSION_EXPIRED);
            failConnection(expiry); // never leave a visually READY but locally expired snapshot
            throw expiry;
        }
    }

    private void set(ClientSnapshot value) { latest.set(value); }

    private void setConnection(ClientSnapshot.Connection next, BackendError error) {
        ClientSnapshot old = latest.get();
        set(new ClientSnapshot(next, null, null, null, null,
                error == null ? null : error.asFailure(), old.lastEvent(), old.lastEventMatchId(), old.revision() + 1));
    }

    private void setPending(String action) {
        ClientSnapshot old = latest.get();
        set(new ClientSnapshot(old.connection(), old.playerId(), old.queue(), old.match(),
                action, old.failure(), old.lastEvent(), old.lastEventMatchId(), old.revision() + 1));
    }

    private void setFailure(BackendError failure, ClientSnapshot.Connection connection) {
        ClientSnapshot old = latest.get();
        set(new ClientSnapshot(connection, old.playerId(), old.queue(), old.match(),
                pendingAction, failure.asFailure(), old.lastEvent(), old.lastEventMatchId(), old.revision() + 1));
    }

    private void failConnection(BackendError error) {
        if (closed) return;
        ++socketGeneration; // discard late events and proof callbacks from this socket
        authenticated = false;
        pendingAction = null;
        snapshotInFlight = null;
        if (error.code() == BackendError.Code.IDENTITY_MISMATCH
                || error.code() == BackendError.Code.SESSION_EXPIRED) session = null;
        setConnection(error.code() == BackendError.Code.SESSION_EXPIRED
                || error.code() == BackendError.Code.IDENTITY_MISMATCH
                ? ClientSnapshot.Connection.EXPIRED : ClientSnapshot.Connection.DISCONNECTED, error);
        abortPending(error);
        if (startup != null && !startup.isDone()) startup.completeExceptionally(error);
        transport.disconnect();
    }

    private void disconnected() {
        // The gateway sends RATE_LIMITED immediately before closing the socket.
        // Keep its actionable cause instead of replacing it with generic OFFLINE.
        ClientSnapshot.Failure last = latest.get().failure();
        failConnection(new BackendError(last != null && "RATE_LIMITED".equals(last.code())
                ? BackendError.Code.RATE_LIMITED : BackendError.Code.OFFLINE));
    }

    private void abortPending(BackendError error) {
        for (Pending value : pending.values()) value.response().completeExceptionally(error);
        pending.clear();
    }

    private static BackendError error(Throwable failure) {
        Throwable root = failure;
        while ((root instanceof CompletionException || root instanceof java.util.concurrent.ExecutionException)
                && root.getCause() != null) root = root.getCause();
        if (root instanceof java.util.concurrent.TimeoutException) {
            return new BackendError(BackendError.Code.TIMEOUT);
        }
        return root instanceof BackendError safe ? safe : new BackendError(BackendError.Code.REQUEST_FAILED);
    }

    private static <T> void complete(CompletableFuture<T> target, T value, Throwable failure) {
        if (failure != null) target.completeExceptionally(error(failure));
        else target.complete(value);
    }

    private <T> CompletableFuture<T> schedule(Supplier<CompletableFuture<T>> action) {
        CompletableFuture<T> output = new CompletableFuture<>();
        worker.execute(() -> {
            if (closed) { output.completeExceptionally(new BackendError(BackendError.Code.CLOSED)); return; }
            try { action.get().whenComplete((value, failure) -> complete(output, value, failure)); }
            catch (RuntimeException error) { output.completeExceptionally(error); }
        });
        return output;
    }

    /** Async lifecycle barrier; after completion caller may stop its supplied executor. */
    public CompletableFuture<Void> shutdown() {
        CompletableFuture<Void> complete = new CompletableFuture<>();
        worker.execute(() -> {
            if (closed) { complete.complete(null); return; }
            closed = true;
            ++socketGeneration;
            authenticated = false;
            session = null;
            pendingAction = null;
            abortPending(new BackendError(BackendError.Code.CLOSED));
            if (startup != null && !startup.isDone())
                startup.completeExceptionally(new BackendError(BackendError.Code.CLOSED));
            snapshotInFlight = null;
            setConnection(ClientSnapshot.Connection.CLOSED, null);
            transport.close();
            complete.complete(null);
        });
        return complete;
    }

    @Override public void close() { shutdown(); }

    /** Trampoline serializes state updates even with a multi-thread worker pool. */
    private static final class SerialExecutor implements Executor {
        private final Executor delegate;
        private final ArrayDeque<Runnable> backlog = new ArrayDeque<>();
        private boolean running;

        private SerialExecutor(Executor delegate) { this.delegate = delegate; }

        @Override public synchronized void execute(Runnable task) {
            backlog.addLast(task);
            if (!running) {
                running = true;
                try { delegate.execute(this::drain); }
                catch (RuntimeException rejected) {
                    running = false;
                    backlog.clear();
                    throw rejected;
                }
            }
        }

        private void drain() {
            for (;;) {
                Runnable next;
                synchronized (this) {
                    next = backlog.pollFirst();
                    if (next == null) { running = false; return; }
                }
                // State callbacks complete their futures with safe errors.
                // Keep the queue alive even if an integration callback misbehaves.
                try { next.run(); }
                catch (RuntimeException ignored) { /* Never log a transport callback or secret. */ }
            }
        }
    }
}
