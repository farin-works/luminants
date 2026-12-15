# Bundled game configuration

**One source of truth:** [`src/assets/manifest.json`](../src/assets/manifest.json). The Rust launcher embeds this JSON at compile time with `include_str!`. It is not read from the game directory, a remotely fetched manifest, a user-editable configuration directory, or a process environment variable. The bundled artwork is [`src/assets/bg.webp`](../src/assets/bg.webp).

## Embedded Luminants client

The single exception to HTTPS artifact URLs is the exact `bundled:luminants` source for mod ID `luminants`, installed as `mods/luminants.jar`. The launcher compiles the checked-in `src-tauri/resources/luminants-fabric.jar` into its binary and verifies its SHA-512 and byte length against the manifest before staging or launch verification. Foreign mods and resource packs cannot use that source. The same staging, rollback, repair and quarantine rules apply.

Run `../fabric_mod/scripts/package_launcher.sh` from this directory using JDK 25. The script assembles the production Fabric JAR without running the test suite, verifies the resulting ZIP and client entrypoint metadata, updates the embedded JAR and pin, and regenerates offline fixtures. Revision starts at 1000 and increases when the packaged JAR's SHA-512 changes; identical bytes retain the revision. If metadata conflicts with an unchanged hash, packaging stops. Include the JAR, manifest and regenerated fixtures in the same release commit.

## Changing the game build

1. Edit `src/assets/manifest.json`: Minecraft / Fabric Loader / Java versions, the approved mod and resource pack records (`id`, `version`, HTTPS `url`, actual `sha512`, byte `size`) and `security.assetHosts` for exact approved CDN hostnames. Only add hosts you control or trust. Do not use wildcard entries.
2. Increment `revisionNumber` and update `revision` when releasing a new game build. Minecraft version, Fabric Loader version and the approved mod/resource-pack list are all read from this JSON; existing upstream metadata must support the combination you select. Java provisioning is currently hardcoded to **Java 25**, so changing `javaMajor` requires a Rust/runtime update.
3. Verify metadata (without downloading JARs): `python3 scripts/verify_remote_pins.py`. For an explicit manual Modrinth metadata refresh, run `python3 scripts/update_manifest_pins.py`, review the resulting diff, and verify again.
4. Regenerate negative test fixtures: `python3 scripts/generate_fixtures.py`. Run the Python, Rust and frontend test suites, build the new Tauri launcher, then distribute the new signed desktop package through your normal updater or installer. There is **no automatic updater implemented or certified** in this repository.

The launcher validates only the explicit release channels `stable` and `experimental`. There is no runtime channel override. Existing binaries do not receive manifest changes automatically.

Runtime game downloads still come directly from official Mojang/Fabric/approved CDN endpoints and are verified using expected hashes. The local `installation.json` is a cache, **never** an alternative source for JVM arguments, URLs or authorized game contents. Updating the bundled manifest requires a new application build, even when the game itself is already installed; installations and checkpoints are revalidated against the new bundled configuration on startup.

The launcher does not require a separate manifest service or manifest signing keys. The trust boundary is the application package: distribute the launcher through a trusted, preferably signed, update channel. Bundling does **not** remove the need to validate actual JAR checksums, trusted endpoints, real installation and the Ely.by session before launching. Ely.by authentication runs directly in the launcher; Luminants Fabric Mod services are separate.
