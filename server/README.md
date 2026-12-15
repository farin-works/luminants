# Luminants Arena — Purpur 26.2 match server

Java 25 plugin for the Luminants backend's trusted game-server contract. The lobby itself remains virtual; the plugin runs assigned 1v1 matches in separate worlds. See [backend contract](../backend/docs/purpur-contract.md).

## Build and deploy

Use a verified JDK 25. The local Purpur download and its extracted libraries are required for the compile classpath. The WorldEdit 7.4.5 Bukkit dependency is fetched from its [official Modrinth release](https://modrinth.com/plugin/worldedit/version/F5ea2ov3) and pinned to its published SHA-512.

```sh
./download.sh
# If Purpur libraries are missing, follow its normal first-start process.
JAVA_HOME=/path/to/jdk25 ./build-plugin.sh
./deploy-plugin.sh /path/to/sumo.schem
```

The build artifact is plugin/build/libs/colosseum-0.1.0.jar. Deploy only with the server stopped. The scripts never change the EULA or authentication properties. You must manually accept the Minecraft server EULA if you agree. Do not expose the backend internal API publicly.

Edit plugins/LuminantsArena/config.yml after first startup. Set the advertised address, backend URL, region, slots and maps. Provision using the backend SERVER_API_KEY environment variable for the first start; subsequent starts use the local credential file (0600). Do not publish that file. Keep online-mode=true. To enable Ely.by on the game server, use the same verified launcher-managed authlib-injector 1.2.8:

```sh
export LUMINANTS_ELY_AUTH=1
export AUTHLIB_AGENT_JAR=/path/to/managed/game/cache/authlib-injector-1.2.8.jar
JAVA_BIN=/path/to/java25 ./start.sh
```

The start script checks the same pinned SHA-256 as the launcher. No live Ely.by handshake has been verified.

## Arena maps and lifecycle

SUPERFLAT is the default for four modes. WORLD_TEMPLATE copies a pre-generated dimension directory under the plugin data directory (must contain `region/`; only `region/`, `entities/` and `poi/` are copied). SCHEMATIC uses WorldEdit to import once into an owned cached template. Purpur 26.2 stores owned arena dimensions under the level directory's `dimensions/minecraft/`; shared level metadata is never copied or removed. The hash incorporates source contents, map configuration, Minecraft version and importer version. Template directory copies and owned world deletion are serialized off-thread; Bukkit creation/unload and first import/save run on the server thread. Do not edit cached worlds. Match release must precede cleanup and fresh readiness. Failed preparations remain disabled. On restart the plugin drains and cancels stale assignments, then prepares worlds and resumes.

### Sumo source

User-supplied xSisyX Sumo Area, author xSisyX. Redistribution/license clearance remains pending; the source is not committed. Original SHA256: 75fc32f651c8dc517eb6cff0e6098bf29f68bcc44356e96ee9506c388c9029f4. Independent read-only analysis: Sponge v2, dimensions 156×90×202, DataVersion 4671, Offset (0,0,0), palette 208, no block entities. Central connected solid platform contains 208 blocks on raw y22, raw x70..85/z94..109. Normalized placement maps it to world y80 and x -8..7/z -7..8. At x -4 and +4,z0 the floors are lapis and smooth stone respectively, with two air blocks above. Default spawns (-3.5,81,0.5) and (4.5,81,0.5) are grounded in this geometry. Kill plane is below y79. Other schematics require explicit geometry review; live world spawn validation runs before advertising readiness.

## Local verification

Use isolated backend PostgreSQL/Redis and a disposable Purpur instance. Enable test-slots before registration for dev matches; never use synthetic participants for ranked slots. The passive/basic adapter uses a native Mannequin LivingEntity, not a fake Player; its movement, health and attacks are test approximations, not real Player parity. Forfeit/disconnect simulate backend lifecycle events. Test backend assignment, real permit admission, combat, rounds, result receipt, cleanup and subsequent readiness. No real Minecraft/Ely.by match or TPS benchmark is claimed by the compile tests. The policyTest executable verifies series and filesystem safety. Public deployment requires live verification, license review and security hardening.

## Callback recovery and admission

The Fabric match channel is `luminants:match`, raw UTF-8 JSON (no Minecraft string or byte-array prefix), version 1, maximum 8192 bytes. Client admission sends `{v:1,type:"permit",matchId,playerId,token}`; the token is the 43-character base64url one-use permit. Server events contain `v`, `type`, `matchId`, monotonically increasing per-match `seq`, `playerAId`, and `playerBId` (platform UUIDs). `state` adds `state:"PLAYING"`, `scoreA`, `scoreB`; `score_updated` adds the two scores (Boxing hits); `round_finished` adds the scores and `winnerId`; `finished` adds `winnerId` and both scores for normal completion (technical disconnect may omit scores). Other modes report round wins. Start, round and finish messages follow backend acknowledgement. Match messages are presentation only; fetch the participant-authorized REST match for the authoritative terminal result and Elo. The server never accepts client scores or winners.

Critical callbacks (participant-connected, start, round event, finish, technical disconnect/forfeit and server failure) are queued on a dedicated bounded writer. The journal is `plugins/LuminantsArena/pending-events.json` (0600, maximum 256 batches / 2 MiB). Each batch is written atomically and fsynced before sending; a winning round and its finish share one ordered batch. Retry preserves the original event IDs and JSON, with exponential backoff capped at 30 seconds. Acknowledged steps are removed atomically. Startup replays persisted callbacks using the existing server credential before cancelling stale assignments or enabling slots. HTTP 400/404/409 are explicit rejections, logged without displaying a win; 401/403 retain pending evidence and fail closed. If a server is offline/revoked or the backend already expired its reservation, replay cannot override backend authorization or recover a cancelled rating. Investigate retained events with the backend operator; do not edit the journal or substitute credentials to force a result.

All journal fsyncs and HTTP requests run off the server thread. Graceful shutdown waits a bounded time for queued writes and requests. A sudden process failure before the asynchronous writer has durably persisted a newly observed event can still lose that observation; no result is confirmed to the client until the backend acknowledges it. This is not a crash-resumable live combat simulation.

Incoming players spawn in the first normal non-arena world, remain spectator at the quarantine spawn, cannot spectate/travel into arenas or interact with combat, and are disconnected if not admitted promptly. A permit is accepted only over a live online-mode connection with the actual encrypted Purpur 26.2 network pipeline. The pinned NMS connection fields and Netty handler names were inspected in the local Purpur binary; failure to resolve them denies admission. This supports direct authenticated connections only, not offline proxy forwarding; actual encrypted Ely.by login remains a live-test requirement.
