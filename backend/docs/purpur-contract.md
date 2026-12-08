# Trusted Purpur server contract

The Purpur plugin itself is not implemented here. All endpoints below are under /internal/v1; restrict to trusted infrastructure. JSON is limited to 16 KiB and unknown fields are rejected. Bootstrap credentials and server credentials are separate from player sessions.

## Provision

Use SERVER_API_KEY (32+ bytes) only for POST /internal/v1/servers/register. Register once, persist the returned serverId and credential securely; the database stores only its SHA-256 digest. Each registration creates a new server. There is no credential rotation/revocation HTTP API: an operator can permanently revoke a server credential through the audited local service method or the [transactional PostgreSQL procedure](security.md#revoke-a-game-server-credential). Provision a new server for rotation.

```sh
BASE=http://127.0.0.1:8080
# Set BOOTSTRAP to the same value as SERVER_API_KEY in .env.
curl -fsS -X POST "$BASE/internal/v1/servers/register" \
  -H "Authorization: Bearer $BOOTSTRAP" -H 'Content-Type: application/json' \
  -d '{"region":"local","address":"127.0.0.1:25565","supportedModes":["sumo"],"capacity":1}'
```

201: {serverId,credential}. Set SERVER_TOKEN to credential. New servers begin OFFLINE. Send a heartbeat repeatedly (e.g. every 10 seconds); stale heartbeat (SERVER_HEARTBEAT_TTL, 30 seconds by default) prevents new assignments. The maintenance sweep marks stale servers offline and affected active matches TECHNICAL_FAILURE without Elo. Add an arena for an enabled supported mode.

```sh
curl -fsS -X POST "$BASE/internal/v1/servers/heartbeat" -H "Authorization: Bearer $SERVER_TOKEN"
curl -fsS -X POST "$BASE/internal/v1/servers/arenas" -H "Authorization: Bearer $SERVER_TOKEN" \
  -H 'Content-Type: application/json' -d '{"modeId":"sumo","name":"arena-1"}'
```

Arena creation returns arenaId, serverId, modeId. Capacity is the number of concurrent arena reservations, not a count of connected players. Registering the same arena name twice is not idempotent.

## Match assignment discovery

Poll GET /internal/v1/servers/assignments with the server credential, e.g.:

```sh
curl -fsS "$BASE/internal/v1/servers/assignments" -H "Authorization: Bearer $SERVER_TOKEN"
```

Returns {items: [...]} of active reserved matches assigned to this server, with matchId, modeId, status, arenaId, arenaName, bestOf and participants [{playerId,elyUuid,nickname}]. Ely UUID may be null for manually seeded profiles. Prepare arena and wait for WAITING_FOR_PLAYERS before admission. The backend does not push assignments to Purpur.

## Match callbacks

Only assigned server credentials can act on a match. Use actual Luminants player UUIDs, not Ely.by profile UUIDs. Send fresh UUID eventId per logical event; retain ID for retries.

| POST suffix under /internal/v1/matches/{id} | Body | Result |
|---|---|---|
| /player-connected | playerId, eventId | records participant connection |
| /start | none | PLAYING; requires both accepted and recorded connected |
| /events | eventId, type, optional playerId, data | records match.round_finished or match.player_disconnected |
| /finish | winnerId, reason, eventId | FINISHED; transactionally applies Elo |
| /server-failure | none | TECHNICAL_FAILURE without Elo |
| /verify-permit | playerId, token | returns playerId, elyUuid, verified |
| /disconnect | playerId, reason, eventId | FINISHED; awards technical win to opponent during PLAYING |

Finish reasons NORMAL, PLAYER_DISCONNECTED, PLAYER_KICKED, PLAYER_FORFEITED. Disconnect accepts only the latter three. Generic events do not finalize matches or determine winners; round scores are not independently verified by the backend. Finish replay with the same winner and reason is idempotent by match state, not eventId. Conflicting winner/reason is 409. Disconnect uses the same match-state idempotency rules as finish. Generic events validate an optional top-level playerId against accepted participants; match.player_disconnected requires it. Data is only event metadata. A maximum of 128 game events per match is persisted; exact retries remain idempotent. Connection and generic event retries must preserve the same eventId, match, type and payload.

Typical errors: 400 invalid JSON/arguments, 401 credentials, 403 wrong assigned server/player, 404 missing match, 409 state conflict, 429 rate limit, 503 storage/unavailable. See OpenAPI.

## Connection authorization

The client obtains its permit via POST /v1/matches/{id}/connect-permit using its own session. On the assigned game server, consume it with:

```sh
curl -fsS -X POST "$BASE/internal/v1/matches/$MATCH/verify-permit" \
  -H "Authorization: Bearer $SERVER_TOKEN" -H 'Content-Type: application/json' \
  -d '{"playerId":"<platform player UUID>","token":"<one-time permit>"}'
```

The returned elyUuid must equal the UUID of the actual Ely.by-authenticated Minecraft connection. Never trust a client-supplied UUID alone. Only then call player-connected. An invalid token does not consume the valid permit. A valid token can be consumed only once. The backend trusts the game server to enforce this check; player-connected itself does not prove permit consumption. The Minecraft transport for this exchange is not implemented. Use TLS and keep permits out of logs.

## Local manual smoke test without Minecraft

Use disposable local Compose infrastructure. Requires curl, openssl, uuidgen, a WebSocket CLI such as websocat, and Bash. Register and heartbeat server/add arena as above. To bypass the unverified external Ely.by gate for this test ONLY, seed two disposable players and hashed backend session tokens directly in local PostgreSQL. This is not an authentication endpoint.

```sh
A=$(uuidgen); B=$(uuidgen)
TA=$(openssl rand -base64 32 | tr '+/' '-_' | tr -d '=\n')
TB=$(openssl rand -base64 32 | tr '+/' '-_' | tr -d '=\n')
HA=$(printf '%s' "$TA" | openssl dgst -sha256 -r | cut -d' ' -f1)
HB=$(printf '%s' "$TB" | openssl dgst -sha256 -r | cut -d' ' -f1)
docker compose -f deployments/compose.yaml exec -T postgres psql -U luminants -d luminants -v ON_ERROR_STOP=1 <<SQL
INSERT INTO players(id,nickname) VALUES ('$A','SmokeA'),('$B','SmokeB');
INSERT INTO auth_identities(player_id,provider,provider_user_id) VALUES ('$A','ely.by','$A'),('$B','ely.by','$B');
INSERT INTO auth_sessions(player_id,token_hash,expires_at,proof_expires_at) VALUES
('$A',decode('$HA','hex'),now()+interval '15 minutes',now()+interval '24 hours'),
('$B',decode('$HB','hex'),now()+interval '15 minutes',now()+interval '24 hours');
SQL
printf 'A=%s token=%s\nB=%s token=%s\n' "$A" "$TA" "$B" "$TB"
```

Keep heartbeat running every 10 seconds in a separate terminal (use the same BASE and SERVER_TOKEN):

```sh
while curl -fsS -X POST "$BASE/internal/v1/servers/heartbeat" -H "Authorization: Bearer $SERVER_TOKEN"; do sleep 10; done
```

Open two separate `websocat ws://127.0.0.1:8080/v1/realtime` terminals. In each send these two messages, substituting TA or TB:
```json
{"v":1,"type":"auth.resume","requestId":"resume","data":{"token":"<TA or TB>"}}
{"v":1,"type":"queue.join","requestId":"join","data":{"modeId":"sumo","region":"local"}}
```

Ensure server heartbeat is fresh. Request session.snapshot repeatedly (or consume available match events) to learn matchId; both players must accept promptly (default 15 seconds). Send to each:
```json
{"v":1,"type":"match.accept","requestId":"accept","data":{"matchId":"<matchId>"}}
```
After both accept, set MATCH to the returned matchId. Confirm status WAITING_FOR_PLAYERS via the assignments endpoint. Within the 30-second join window obtain and consume both permits, report both players, start, and finish (requires jq):

```sh
for PLAYER in "$A" "$B"; do
  PLAYER_TOKEN="$TA"
  if [ "$PLAYER" = "$B" ]; then PLAYER_TOKEN="$TB"; fi
  PERMIT=$(curl -fsS -X POST "$BASE/v1/matches/$MATCH/connect-permit" \
    -H "Authorization: Bearer $PLAYER_TOKEN" | jq -er .token)
  curl -fsS -X POST "$BASE/internal/v1/matches/$MATCH/verify-permit" \
    -H "Authorization: Bearer $SERVER_TOKEN" -H 'Content-Type: application/json' \
    -d "{\"playerId\":\"$PLAYER\",\"token\":\"$PERMIT\"}"
  curl -fsS -X POST "$BASE/internal/v1/matches/$MATCH/player-connected" \
    -H "Authorization: Bearer $SERVER_TOKEN" -H 'Content-Type: application/json' \
    -d "{\"playerId\":\"$PLAYER\",\"eventId\":\"$(uuidgen)\"}"
done
curl -fsS -X POST "$BASE/internal/v1/matches/$MATCH/start" -H "Authorization: Bearer $SERVER_TOKEN"
FINISH="{\"winnerId\":\"$A\",\"reason\":\"NORMAL\",\"eventId\":\"$(uuidgen)\"}"
for i in 1 2; do
  curl -fsS -X POST "$BASE/internal/v1/matches/$MATCH/finish" \
    -H "Authorization: Bearer $SERVER_TOKEN" -H 'Content-Type: application/json' -d "$FINISH"
done
curl -fsS "$BASE/v1/matches/$MATCH" -H "Authorization: Bearer $TA"
curl -fsS "$BASE/v1/players/$A/ratings"
curl -fsS "$BASE/v1/players/$B/ratings"
curl -fsS "$BASE/v1/players/$A/matches?mode=sumo"
```

Expect FINISHED, winner Elo 1016 and loser Elo 984 in sumo, other modes at 1000, one rated match each (calibration), no second rating change after replay. The smoke test simulates server authority and does not test Minecraft login, arena preparation, combat or real Ely.by. With default rating settings these values apply to fresh players. Requeueing the same pair in the same mode/region immediately after a finished match waits for MATCH_REMATCH_COOLDOWN (default 60s); queue entries expire after MATCH_QUEUE_TTL (default 5m). Use fresh disposable DB to repeat. Remove smoke infrastructure when done (normal compose down retains PostgreSQL volume).
