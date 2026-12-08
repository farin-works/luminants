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

SUPERFLAT is the default for four modes. WORLD_TEMPLATE copies a pre-generated world directory under the plugin data directory (must contain level.dat). SCHEMATIC uses WorldEdit to import once into an owned cached template. The hash incorporates source contents, map configuration, Minecraft version and importer version. Template directory copies and owned world deletion are serialized off-thread; Bukkit creation/unload and first import/save run on the server thread. Do not edit cached worlds. Match release must precede cleanup and fresh readiness. Failed preparations remain disabled. On restart the plugin drains and cancels stale assignments, then prepares worlds and resumes.

### Sumo source

User-supplied xSisyX Sumo Area, author xSisyX. Redistribution/license clearance remains pending; the source is not committed. Original SHA256: 75fc32f651c8dc517eb6cff0e6098bf29f68bcc44356e96ee9506c388c9029f4. Independent read-only analysis: Sponge v2, dimensions 156×90×202, DataVersion 4671, Offset (0,0,0), palette 208, no block entities. Central connected solid platform contains 208 blocks on raw y22, raw x70..85/z94..109. Normalized placement maps it to world y80 and x -8..7/z -7..8. At x -4 and +4,z0 the floors are lapis and smooth stone respectively, with two air blocks above. Default spawns (-3.5,81,0.5) and (4.5,81,0.5) are grounded in this geometry. Kill plane is below y79. Other schematics require explicit geometry review; live world spawn validation runs before advertising readiness.

## Local verification

Use isolated backend PostgreSQL/Redis and a disposable Purpur instance. Enable test-slots before registration for dev matches; never use synthetic participants for ranked slots. The passive/basic adapter uses a native Mannequin LivingEntity, not a fake Player; its movement, health and attacks are test approximations, not real Player parity. Forfeit/disconnect simulate backend lifecycle events. Test backend assignment, real permit admission, combat, rounds, result receipt, cleanup and subsequent readiness. No real Minecraft/Ely.by match or TPS benchmark is claimed by the compile tests. The policyTest executable verifies series and filesystem safety. Public deployment requires live verification, license review and security hardening.
