# Project Colosseum — implementation and local verification

**Date:** 2026-12-08 (Bishkek)
**Status:** source implementation and reproducible local builds available; **not production-ready** and **no live authenticated match has been demonstrated**.

The feature integrates the existing Luminants Go backend with a separate Purpur 26.2 Java 25 plugin. Client interaction remains specified by the versioned API contracts. Luminants Launcher owns the verified Minecraft installation and Ely.by startup. No client, Launcher or Purpur server was started during the server implementation. The server EULA was not changed or automatically accepted.

## Architecture and responsibilities

| Part | Code / authoritative contract | Responsibility |
|---|---|---|
| Backend | `backend/internal/{matches,matchmaking,gameservers,connectpermits,devbots,ratings,realtime}`; `backend/api/openapi.yaml` | Matchmaking, acceptance, server credential lifecycle, allocation, admission receipts, terminal result, Elo, TEST scope |
| Purpur / Luminants Arena | `server/plugin/src/main/java/org/luminants/colosseum/` | Game-world instances, actual Bukkit combat events, five mode rules, server callbacks, physical synthetic test entity |
| Future Fabric client | `backend/docs/fabric-contract.md` | Contract for authenticated queue flow, permit handling, in-game HUD data, results and reconnect behavior |
| Launcher | `launcher/README.md` | Managed installation, integrity checks, Ely.by/authlib agent and user settings |
| References | `backend/docs/{purpur-contract,fabric-contract,security,threat-model,dev-test-bots}.md`, `assets/Luminants_Rating_System.md` | Security and game protocol sources of truth |

The documented client protocol uses queue.join/queue.leave over authenticated WebSocket. On match.found, a future client accepts or declines, awaits authoritative backend confirmation and obtains a short-lived connect permit. On joining the assigned game server it sends a one-use permit through the bounded `luminants:match` play payload. The Purpur plugin compares authenticated Ely UUID against backend verify-permit, records player-connected, runs the match and submits events/finish. Backend calculates Elo and exposes the authoritative result.

## Arena engine and maps

**SUPERFLAT, SCHEMATIC and WORLD_TEMPLATE** are supported in `WorldProvider`. `ArenaManager` maintains isolated match instances and prepares/validates worlds before exposing a slot as READY. New or released slots are DISABLED in PostgreSQL until they pass a readiness callback. A template/world hash includes map contents, configuration and relevant software versions; the initial Sumo WorldEdit import generates a reusable template, and later instances copy the cached template. File operations use a bounded background executor; Bukkit world creation, unload and entity changes remain on the main thread. Owned world markers protect cleanup from deleting arbitrary worlds.

| Mode | Temporary source | Format | Default equipment / special rule |
|---|---|---|---|
| Sumo | `SCHEMATIC: sumo.schem` | BO5, first to 3 | Empty hands; knockback and kill plane decide round |
| Boxing | `SUPERFLAT` | First to 100 hits | No ordinary damage deaths; server counts valid hits |
| UHC | `SUPERFLAT` | BO1 | Diamond kit, 4 golden apples, natural regeneration disabled |
| Pot / NoDebuff | `SUPERFLAT` | BO3 | Diamond kit, 12 strong healing splash potions |
| Vanilla End Game | `SUPERFLAT` | BO1 | Netherite kit and configurable block/item rules |

**Default balancing values above were selected for development**; they are provisional, adjustable in `server/plugin/src/main/resources/config.yml`, and have not been validated in live combat. Sumo spawns are also configured there. Map changes should not require recompiling PvP modes.

The Sumo file in `/home/arkfarin/Downloads/sumo.schem` was inspected read-only: Sponge v2, DataVersion 4671, size 156×90×202, Offset 0/0/0, 208 palette entries, 0 block entities, no command blocks/TNT in the palette, Axiom 5.2.1. Metadata names **xSisyX** as the author and the map **xSisyX Sumo Area**. The central connected platform has 208 solid positions at schematic y22, and validated standing locations correspond to approximately (-3.5,81,0.5) and (4.5,81,0.5) after the configured transform. Public distribution still needs permission from the author. The schematic itself has **not** been committed.

## Backend and test participant

Arena registration is idempotent. Revoked servers are rejected; drain/resume uses the existing persisted server credential. The backend stores a durable `match_admissions` receipt on one-time permit consumption, and ordinary player-connected events require it. Event IDs are stored with idempotency enforcement. A normal match can affect real Elo only once, in a backend database transaction.

Development bots are disabled in production and require `APP_ENV=test`, an exclusively loopback listener, `DEV_BOTS_ENABLED=true` and an independent strong `DEV_BOT_TOKEN`. The dev API creates a synthetic profile with a five-minute expiry, 16-bot ceiling and requestId-based idempotency. A targeted match can be created with `targetPlayerId`, or a bot can enter the separate dev test queue and be paired only with a real player who explicitly opts into that test queue via an operator action. TEST matches reserve test-only arena slots, never change public ratings or enter normal leaderboards/history. See `backend/docs/dev-test-bots.md` for exact curl commands, modes and cleanup.

Purpur uses a real physical **Mannequin LivingEntity** for test-only passive/basic behavior and supports forfeit/disconnect simulation. A Mannequin is **not** a Bukkit Player, fake Ely.by profile or a perfect representation of Minecraft PvP physics. Its knockback, damage and movement require a real EULA-approved server smoke test. Simultaneous Sumo falls in one adjudication tick trigger a replay of that round without awarding either participant a point.

## Client/server contract

The future client must follow `backend/docs/fabric-contract.md` for the authenticated queue and match lifecycle. Purpur owns server-side validation of the versioned `luminants:match` channel; client HUD and results must display only backend-confirmed values. The earlier client implementation is excluded from the clean historical baseline.

A live Ely.by-authenticated client-to-Purpur match and visual in-game HUD checks have not been demonstrated.

## Build and local deployment

1. Prepare Java 25 and run `cd server && ./download.sh && JAVA_HOME=/path/to/jdk25 ./build-plugin.sh`. WorldEdit is fetched by the pinned script, and the server plugin JAR appears at `server/plugin/build/libs/colosseum-0.1.0.jar`.
2. With the local server stopped, run `cd server && ./deploy-plugin.sh /home/arkfarin/Downloads/sumo.schem`. The script installs the plugin JAR and Sumo into the LuminantsArena plugin data folder. Configure `plugins/LuminantsArena/config.yml`, region, server address, backend and arena slot counts.
3. Configure backend PostgreSQL/Redis and apply migrations through `00008_admission_receipts.sql`. Set a strong server bootstrap key and make the game API accessible only on a trusted interface/TLS connection. Configure Ely.by server authentication with the verified authlib-injector as explained in `server/README.md`. Keep `online-mode=true`.
4. The owner must separately accept the Minecraft server EULA if they agree. Only then start a disposable local Purpur server through its normal launcher, manually observe plugin startup/ready state and run a real match. No production infrastructure changes are authorized by this report.
5. Distribute a new Fabric client only after its independent build, packaging, integrity checks and real Launcher-managed game validation are complete.

## Local validation (actually performed)

- Backend `go test ./...`, `go test -race ./...`, `go vet ./...` passed; prior to the last small reconnect-snapshot change, e2e/integration tests also ran against **isolated PostgreSQL 17 and Redis 7**. Those disposable test containers were stopped afterward. Follow-up Go tests/vet compile clean; the last snapshot assertion was **not rerun against a database**.
- Purpur plugin compiled successfully with verified Temurin Java 25; Gradle build and dedicated series/filesystem safety policy checks passed.
- Server callback tests use a loopback mock backend to simulate HTTP 503, durable replay with the **same eventId** after an acknowledgement crash window, two-event batch advancement and invalid/symlinked/oversized journal rejection. Event writes use a bounded asynchronous persistence queue to avoid gameplay-thread fsync.
- The final server plugin JAR SHA-256 is `83a28c94f2b9da52d98afe0c8f108c00da7272eca108fcfbc953185e37d8546b`. The last Java 25 Gradle build, including `policyTest`, passed after the quarantine teleport fix.
- Launcher: Rust **84 unit + 1 integration** tests, `cargo fmt --check`, **44 frontend tests** and `pnpm build` passed at the time of the report; a new embedded Fabric artifact requires fresh verification.

## Security review and remaining acceptance gates

Implemented protections include separation of bootstrap/server/dev credentials, explicit test scope, real provider identity comparison, one-use permits, durable admission receipts, arena ownership fencing, size-checked game payloads, defensive map source paths, WorldEdit dependency hashing and backend event idempotency.

**Production approval is blocked** pending a live Ely.by-authenticated client-to-Purpur login (including validation of the version-specific encrypted-connection access), actual Sumo import/spawn/kill-plane testing, physical Mannequin knockback verification, repeated world reset/cancellation/crash recovery, two simultaneous arenas, spectator quarantine testing, sustained TPS/MSPT/FPS measurements, acceptance/decline/reconnect timing, a **live** backend-outage journal/replay test and real Elo progression with an isolated test season. Live Windows packaging/runtime compatibility is likewise unverified. Public Sumo-map redistribution permission is also outstanding.

Test-only dev equipment and behavior, one Purpur instance with multiple 1v1 worlds, Mannequin rather than a true Player bot, normalized Sumo placement and early/late disconnected result behavior are **engineering decisions made without additional user approval**. They should be revised after live balance and safety verification.

No commit was pushed or released.

## Logical commits

Key changes: backend test-match scoping and admission, Purpur plugin and arena lifecycle, match scores, reconnect snapshots, atomic readiness, durable callbacks and quarantine admission. Historical Git IDs must be resolved through the rewritten history.
