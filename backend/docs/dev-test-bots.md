# Isolated Colosseum development test bots

The development-only REST API provides a synthetic participant without issuing a fake Ely.by identity or bypassing Minecraft login security for real players. A synthetic profile has `players.is_synthetic=true`, no `auth_identities`, an expiring `dev_test_bots` row and can only be assigned to `matches.scope='TEST'`. These matches reserve **test-only arenas**, never update `player_ratings` or `rating_transactions`, and do not appear in public history or leaderboards. Server assignments include `testMatch=true` and the synthetic participant's behavior for the physical server-side bot adapter.

## Enable explicitly on an isolated machine

In a disposable `APP_ENV=test` deployment, bind API exclusively to a loopback address (e.g. `HTTP_ADDR=127.0.0.1:8080`), set `DEV_BOTS_ENABLED=true` and generate a cryptographically random `DEV_BOT_TOKEN` different from `SERVER_API_KEY` and `METRICS_TOKEN` (minimum 32 characters with meaningful entropy). Endpoint requests must originate from loopback and include `Authorization: Bearer $DEV_BOT_TOKEN`. Neither the server bootstrap credential nor a normal player session authenticates these routes. The routes are entirely absent in other environments.

Provision a normal Purpur server with at least one test-only arena using its server token:

```sh
curl -X POST "$BASE/internal/v1/servers/arenas" \
  -H "Authorization: Bearer $SERVER_TOKEN" -H 'Content-Type: application/json' \
  -d '{"modeId":"sumo","name":"sumo-test-1","test":true}'
```

Once Purpur actually prepares the map, the plugin must call `/internal/v1/servers/arenas/{arenaId}/readiness` with `{"ready":true}`. A missing or damaged map is never replaced by an imaginary test arena.

## Targeted end-to-end development match

Provide the **real Luminants platform playerId** of a locally authenticated Ely.by-backed test participant. `requestId` is a fresh UUID; reuse the same UUID with exactly the same request body for a safe retry.

```sh
curl -fsS -X POST "$BASE/internal/dev/v1/test-bots" \
  -H "Authorization: Bearer $DEV_BOT_TOKEN" -H 'Content-Type: application/json' \
  -d '{"requestId":"11111111-1111-4111-8111-111111111111","modeId":"sumo","region":"local","behavior":"passive","action":"targeted","targetPlayerId":"22222222-2222-4222-8222-222222222222"}'
```

Response contains `botId`, `matchId`, `status=ASSIGNED`, `expiresAt`, `testMatch=true`. The backend automatically accepts the synthetic participant; the real player must accept within the usual deadline. After receiving the assignment, Purpur must materialize the physical synthetic player/bot. A database record alone is insufficient proof of physical combat behavior.

## Isolated test queue

To test a queue without specifying a target beforehand, submit the same request with `"action":"enqueue"` and omit `targetPlayerId`. This inserts a real row into `dev_test_queue` with a five-minute expiry. A trusted local operator can explicitly opt a real Ely.by-backed participant into the same test mode and region:

```sh
curl -fsS -X POST "$BASE/internal/dev/v1/test-players/enqueue" \
  -H "Authorization: Bearer $DEV_BOT_TOKEN" -H 'Content-Type: application/json' \
  -d '{"playerId":"22222222-2222-4222-8222-222222222222","modeId":"sumo","region":"local"}'
```

The test maintenance loop pairs matching dev participants through the same `MatchService` as regular games, but reserves only test arenas. `match.accept`, `verify-permit`, `start`, `finish` and all state callbacks use the normal security rules. The system accepts the synthetic side automatically and waits for the real player. An unavailable test arena leaves the test queue pending; it never consumes a public ranked reservation.

Supported behaviors are `passive`, `basic`, `forfeit` and `disconnect`. Maximum active synthetic bots: 16; TTL: 5 minutes. To expire a bot and remove its pending test queue entry:

```sh
curl -fsS -X DELETE "$BASE/internal/dev/v1/test-bots/$BOT_ID" \
  -H "Authorization: Bearer $DEV_BOT_TOKEN"
```

Bot expiration does not invent a winner or change Elo; existing match cleanup is governed by ordinary timeout/failure rules. An expired bot's identity and test match history remain in the isolated database for audit rather than being destructively erased.

## Verification boundaries

Integration tests under `tests/integration/devbots_test.go` check scoped arena allocation, idempotency, synthetic identity, isolated queue pairing, auto-accept, duplicate finish and the absence of public rating/history writes. These are backend tests; verifying a real Purpur NPC's knockback and WorldEdit map geometry requires separate live server testing in an EULA-approved environment.
