---
name: colosseum
description: Develop and verify Luminants Arena on Purpur 26.2 with Java 25, WorldEdit, backend admission/arena contracts, five PvP modes and test-only physical bots.
---

# Scope

Use this skill for work in `server/plugin/`, `server/build-plugin.sh`, `server/deploy-plugin.sh` and `server/start.sh`. Read the root `AGENTS.md`, `server/AGENTS.md`, `server/README.md`, `backend/docs/purpur-contract.md`, `backend/docs/security.md`, `backend/docs/threat-model.md` and `assets/Luminants_Rating_System.md` before changing match rules or endpoints. The authoritative HTTP/WebSocket contract lives under `backend/`, and all ratings remain there.

# Toolchain and provenance

- Target **Purpur/Minecraft 26.2** with **Java/JDK 25**. Compile with verified JDK 25; a local Java 27 compiler or a JRE is not proof of the required toolchain.
- Install the matching local Purpur JAR and build-time API through the server's existing scripts. Use **WorldEdit Bukkit 7.4.5** for Sponge schematic import; `server/download-worldedit.sh` pins a SHA-512. Check the actual jar before using library APIs. Do not write another schematic NBT parser.
- Run `JAVA_HOME=/verified/jdk25 ./server/build-plugin.sh` from the repository root, then inspect `server/plugin/build/libs/` and run the tests. No Minecraft client or Launcher should be launched automatically.
- Never accept or rewrite the Minecraft EULA automatically, turn off `online-mode`, disable Ely.by checks, read PrismLauncher files or launch against an unrelated profile.

# Server-authoritative invariants

- The backend owns matchmaking, match status, rematches, Elo, calibration and test scope. The plugin owns Bukkit events, real PvP damage/hit rules, rounds, scoreboard data and arena cleanup.
- Registration is idempotent by `(serverId,modeId,name)`. A new/released slot starts **DISABLED**, and becomes READY via `POST /internal/v1/servers/arenas/{arenaId}/readiness` only after the world is validated, reset and loaded. Do not re-advertise a reserved slot.
- Reuse the persisted permission-`0600` server credential. `drain` on shutdown and `resume` on startup are separate from heartbeat. Revocation and disconnected backend must fail closed.
- An actual participant can enter only after a successful single-use permit verification by the backend, durable admission receipt and UUID comparison against the Ely.by-authenticated Minecraft connection. Treat any unverified connection as quarantined, including on reconnect and transport failure.
- Never trust Fabric packets for damage, hits, winners, ranks, Elo or server identity. All game payloads are versioned, size-limited and scoped to a match; never include backend credentials or expose session secrets in logs.
- Deliver critical callbacks with a stable event ID across retries. Bound persistent queues and backoff. A failed backend finish must not be presented as a confirmed victory, and no result can affect Elo twice.

# Worlds and concurrency

- `ArenaManager` owns arena states and reset, `WorldProvider` owns SUPERFLAT / SCHEMATIC / WORLD_TEMPLATE sources; keep PvP code independent from world templates.
- Sumo metadata is recorded in `server/README.md`. The original schematic is a user-owned local file, is **not committed**, and cannot be publicly redistributed without permission from author **xSisyX**. Never invent map geometry or silently replace failed Sumo with Superflat.
- Cache a WorldEdit-imported immutable template using source bytes, settings and game version. Creating worlds, entity changes and Bukkit API calls require the Minecraft server thread. Bulk copies, hashing and deletion belong on bounded background executors.
- Never delete an arbitrary world, follow symlinks or remove a loaded world directory. Delete only paths that are verified to be owned by this plugin; quarantine a failing arena.
- Restrict spectators, spectators' teleports, inventory, blocks, damage and foreign players. Reset each player's health, food, effects, movement and equipment across rounds. The test-only `Mannequin` is a **LivingEntity**, never a Player or a fabricated Ely identity.

# Verification / handoff

Run the Java 25 Gradle build, series/filesystem tests, `git diff --check` and relevant Go backend integration tests. For a new endpoint, synchronize `backend/api/openapi.yaml`, its docs, migrations and security regressions. For client protocol changes, coordinate a future native client against `backend/docs/fabric-contract.md` and `backend/docs/purpur-contract.md`; package it only after a separate verified build.

Report which checks ran, which were skipped and whether the actual Launcher-managed Minecraft client, authlib-injector, Purpur server, Sumo paste, spectator admission, world recovery and physical knockback were tested. Never claim a live Ely.by-authenticated match or production readiness based only on JUnit/Gradle/mock tests. Preserve unrelated changes; do not push.
