# Fabric client contract (v1)

HTTP API: see [OpenAPI](../api/openapi.yaml). WebSocket: `ws://127.0.0.1:8080/v1/realtime` locally; use WSS in deployment. Send text JSON, maximum message size 16 KiB. Connection limits default to 2000 global and 32 per source. Unauthenticated sockets expire after 60 seconds. No WebSocket compression. At most 180 incoming messages per connection per one-minute window; the next message triggers RATE_LIMITED and closes the connection. Respond to control ping frames (server sends every 20s, timeout 8s).

Client envelope: v=1, type (1–64 characters), requestId (optional, max 128 characters; recommended unique per request), data. Server sends v, type, eventId (UUID), timestamp (UTC), data, and echoes requestId on correlated responses. Unsolicited snapshots and lifecycle events omit requestId. requestId is a correlation field, not an idempotency key.

## Authentication

```json
{"v":1,"type":"auth.challenge","requestId":"a1","data":{"username":"Steve"}}
```

Response type auth.challenge, data example:
```json
{"challenge_id":"1234567890123456789012345678901234567890","server_id":"1234567890123456789012345678901234567890","expires_in":30}
```

Use Ely.by's session/join with the client's own accessToken, selectedProfile and server_id. On success, send:
```json
{"v":1,"type":"auth.verify","requestId":"a2","data":{"challengeId":"1234567890123456789012345678901234567890"}}
```

auth.authenticated data contains player {id,nickname,country_code,account_status,last_seen_at}, session {token,player_id,expires_at,proof_expires_at}, and ely_uuid (the UUID actually verified through Ely.by hasJoined). The launcher UUID must be compared with ely_uuid, never with the internal Luminants player.id, which identifies a separate database row. This response intentionally uses snake_case fields. Followed by session.snapshot. Failed verification consumes the challenge: start again. A challenge can only be verified on the socket that issued it. Authentication is a one-time transition per socket; reconnect to switch session. Authentication operations are limited to ten per connection and sixty per source IP per 60-second Redis window. Exceeding a limit yields REQUEST_FAILED. Live provider acceptance remains unverified; see [Ely.by gate](elyby-verification.md) and the opt-in TestLiveElyHasJoined procedure in [README](../README.md).

For reconnect:
```json
{"v":1,"type":"auth.resume","requestId":"a3","data":{"token":"<opaque backend token>"}}
```
auth.resumed data is {playerId}; followed by snapshot. Refresh using POST /v1/sessions/refresh with Authorization: Bearer token; replace the token with the returned one and reconnect/resume. Revoke via POST /v1/sessions/revoke. Refresh cannot extend the external proof deadline; after proof expiry perform a fresh auth.challenge/auth.verify on a new connection. Never send Ely.by credentials to the backend.

## Commands

| Client type | data | Response type |
|---|---|---|
| ping | {} | pong |
| auth.challenge | username | auth.challenge |
| auth.verify | challengeId | auth.authenticated, session.snapshot |
| auth.resume | token | auth.resumed, session.snapshot |
| session.snapshot | {} | session.snapshot |
| queue.join | modeId, region | queue.joined |
| queue.leave | {} | queue.left |
| match.accept | matchId | session.snapshot |
| match.decline | matchId | session.snapshot |

Queue and match commands require authenticated connection. Protected commands revalidate the current session; the heartbeat and event stream also revalidate (event polling approximately every two seconds) and closes an invalid session with error code SESSION_EXPIRED. Authenticated presence is written on auth/resume and renewed every 20 seconds with a 45-second Redis TTL; a disconnect removes the key only if its value still matches this connection. Presence is not an exclusive-login guarantee or public online-status API. No client command can start or finish a rated match.

```json
{"v":1,"type":"queue.join","requestId":"q1","data":{"modeId":"sumo","region":"local"}}
```

queue.joined data: playerId, modeId, region, seasonId, elo, joinedAt, ticket (UUID). Queue entries expire after MATCH_QUEUE_TTL (default 5 minutes); check snapshot and rejoin if expired. The same pair is not matched again in the same mode and server region until MATCH_REMATCH_COOLDOWN (default 60 seconds) after a FINISHED match; 0s disables this check. A cooldown does not prohibit joining the queue.
```json
{"v":1,"type":"session.snapshot","requestId":"s1","data":{}}
```

Example snapshot:
```json
{"v":1,"eventId":"066fdb08-d267-41a0-bdbf-cec76b6cf945","requestId":"s1","type":"session.snapshot","timestamp":"2026-11-30T05:00:00Z","data":{"playerId":"11111111-1111-4111-8111-111111111111","queue":null,"match":{"matchId":"22222222-2222-4222-8222-222222222222","modeId":"sumo","status":"AWAITING_ACCEPTANCE","serverId":"33333333-3333-4333-8333-333333333333","acceptDeadline":"2026-11-30T05:00:15Z","selfAccepted":false},"state":"LOBBY_READY"}}
```

state is currently always LOBBY_READY; derive UI state from queue and match. match is null when no active match. Snapshot does not contain server address or arena ID.

```json
{"v":1,"type":"match.accept","requestId":"m1","data":{"matchId":"22222222-2222-4222-8222-222222222222"}}
```

Both players must accept before deadline. Use match.decline with same payload to cancel. Errors use type error with data {code,message}; invalid envelope/text uses INVALID_MESSAGE; rejected commands generally REQUEST_FAILED; exceeding the connection message limit emits RATE_LIMITED without a requestId. Do not infer exact domain error from REQUEST_FAILED.

After a match ends, snapshot no longer includes it; GET /v1/matches/{id} (participant token) retrieves terminal state, finish reason, winner, start/end/duration, round event count, final recorded `scoreA`/`scoreB` (nullable), participant nicknames, confirmed Elo before/after/delta and `testMatch`. The `tier` and `calibrationProgress` are included only when the match's final Elo is the player's latest authoritative rating; the server does not reconstruct unsupported historical tier ranks. Test matches omit Elo entirely. Public ratings/history omit test matches. GET /v1/leaderboards/{mode}/players/{playerId}/position returns a calibrated eligible player position or 404.

## Durable match events

The gateway polls participant-scoped PostgreSQL match_events approximately every two seconds and replays up to 100 rows per poll, beginning 30 minutes before the initial stream cursor. It emits:

| Type | Meaning |
|---|---|
| match.found | Match created |
| match.ready | Both players accepted |
| match.started | Server started the match |
| match.finished | Rated match completed |
| match.cancelled | Match cancelled without rating |
| match.technical_failure | Infrastructure failure without rating |
| match.player_connected | Server connection event |
| match.round_finished | Server round event |
| match.player_disconnected | Server event log (not itself a result) |

Each event has data {matchId}; the eventId is the original database event UUID, not a new identifier on replay. Timestamp is emission time. Deduplicate by eventId, reconcile against snapshot/GET match, and tolerate replay of already-terminal matches. No client cursor/acknowledgement or unbounded replay guarantee exists.

```json
{"v":1,"eventId":"066fdb08-d267-41a0-bdbf-cec76b6cf945","type":"match.ready","timestamp":"2026-11-30T05:00:10Z","data":{"matchId":"22222222-2222-4222-8222-222222222222"}}
```

## Connect permit

When the snapshot indicates WAITING_FOR_PLAYERS, POST /v1/matches/{id}/connect-permit with the player's bearer token. No request body. The response contains matchId, serverId, arenaId, serverAddress, token, expiresInSeconds (at most 30 seconds). Each new issuance replaces the previous permit. Pass the token and platform playerId to the assigned Minecraft server using a restricted game connection exchange; never put the token in a URL or logs. The game server must independently authenticate the Minecraft peer against Ely.by and compare the UUID returned by verify-permit before admitting the player. Backend now writes a durable admission receipt during one-time verification, and no real participant may produce `player-connected` without it.
