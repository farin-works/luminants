# Validation and release gates

Do not mark a scenario successful merely because a fixture or interface rendered it. The launcher requires Mojang distribution endpoints, Fabric, a Java 25 runtime and the pinned artifacts. Its responsibility ends at local game bootstrap. The planned Luminants Fabric Mod must implement in-game authentication and Minecraft Java Edition ownership verification before the full client can be released for authenticated play. These mod features are not implemented yet.

## Local verification commands

```sh
pnpm install --frozen-lockfile
pnpm build
python3 -m unittest discover -s tests -v
pnpm test
cd src-tauri && cargo test --locked
```

Run `python3 scripts/verify_remote_pins.py` from the launcher root for a separate online metadata-only check (Windows: `python scripts/verify_remote_pins.py`). It compares official Mojang, Fabric and Modrinth JSON with pinned versions, dependency constraints, sizes and hashes; it does not download the actual artifacts. Run the offline fixture suite, frontend build and tests, Rust tests and formatting, and debug native compilation locally on Linux and Windows. Automated GitHub Actions workflows are not currently configured.

Verify that both debug and release builds start without a manifest server, environment setup or signing keys. Confirm that a malformed or unsupported `src/assets/manifest.json` causes a build-time/test failure or explicit startup error rather than silently using a cached release. The bundled image must load without an extra HTTP request.

Python tests verify the bundled manifest and offline fixtures generated from the same file. See [fixture instructions](../mock/fixtures/README.md). A local fixture is never used as a replacement runtime manifest.

## Manual end-to-end acceptance

1. Provision a separate, empty install directory with no existing Minecraft data. Build an app whose `src/assets/manifest.json` contains the reviewed immutable artifact pins and approved HTTPS hosts.
2. Launch on Linux x64 and Windows x64 without any configuration environment or manifest service, verify the packaged background, and confirm offline startup works when no game is already installed. Installing missing game files still requires connectivity.
3. Confirm startup and installation require no launcher account configuration, do not open a sign-in browser or access the old OS credential entry, and never claim a player is authenticated. Use a licensed test account for eventual full-client acceptance.
4. Install the exact Minecraft 26.2 Fabric Java 25 build and seven mod JARs. Verify all library/asset/native hashes and observe actual download progress. The main button must show the current stage's percent (only if known), processed/total size, and switch to `ПАУЗА` while installing.
   - Pause mid-transfer and confirm no download continues after reaching `ПРОДОЛЖИТЬ`; continue and verify hashes. A Range/If-Range resume is permitted only with valid partial metadata, a strong ETag and a matching response; otherwise restart the affected artifact safely.
   - Pause, close the launcher, restart it and confirm the resumable state survives without another installation from scratch. Also force-close during a download and restart, then validate the cached partials.
   - Disconnect the network during an active download, restore connectivity and confirm the continue/retry action; reject locally altered plans and unverified artifacts.
   - While paused, delete every downloaded/installed game and cache artifact in a throwaway installation directory and confirm the primary action changes to `УСТАНОВИТЬ` after focus/refresh. Never perform this test against a player's existing game installation.
   - Verify that losing or corrupting a single partial file only redownloads that file, and existing verified cache and unrelated user resource packs are preserved.
5. Launch the development game process from a path containing spaces. Verify local startup with an isolated local identifier and no Minecraft access token, then clean process termination. Reopen the launcher and repeat. A title screen or a locally started process does not establish a verified account or entitlement. Online authentication is unavailable without the mod; servers requiring official online-mode session validation may reject the connection.
6. Corrupt a test mod JAR. Verify download repair replaces it and unknown JARs move into an out-of-instance quarantine before next launch, without destroying a user's resource packs.
7. Test an update delivered as a newly built launcher with edited `src/assets/manifest.json`. Verify changes to the revision and artifact pins are picked up, installed JAR hashes are rechecked, incompatible plans are rejected and valid user packs survive. Full 26.1-to-26.2 migration remains unverified.
8. Test restricted JVM arguments, malicious symlinks, unsafe external URLs, unapproved artifact hosts, unrecognized schema, invalid fields and unsafe downloads.
9. Check native window controls, visibility and overflow at minimum 900 × 620 and 1200 × 760 on both OSes, including reduced-motion settings.

**Evidence required for release:** real installation and local game process logs with sensitive information redacted; native platform test results, Windows signed packages, Linux package smoke, reviewed bundled manifest, app package signing if required, updater/signing policy and an approved client distribution plan. Full-client release additionally requires separate in-game authentication and ownership acceptance.

## Future in-game authentication acceptance

The Luminants Fabric Mod and its backend must establish a legitimate authenticated Minecraft profile and valid ownership before permitting authenticated play or access to Luminants services. Missing entitlement, failed authentication or expired credentials must not be treated as successful authentication. Test real licensed and unlicensed accounts, cancellation, failure, expiry and session handling on both target operating systems once the integration exists. The launcher does not implement these checks, and its local bootstrap and offline test suite cannot prove them.

## Legacy account cleanup

Older launcher builds stored a refresh-token record in the current OS user's native credential store under service `cc.luminants.launcher.microsoft` and user `active-account-v1`. Removing the launcher authentication code does not delete these previously stored records.

On Linux, open the desktop's Secret Service password manager (for example Seahorse) and locate the entry using the exact service and account attributes. On Windows, open Credential Manager > Windows Credentials > Generic Credentials and locate the entry matching those identifiers. Remove only the matching legacy launcher entry if it exists; do not reveal its secret or delete unrelated entries. The new launcher has no reason to read or migrate it. Local removal does not revoke any previously issued credentials or app consent; revoke obsolete consent separately through the account's official settings if appropriate.

Remove obsolete `LUMINANTS_MICROSOFT_*` and `LUMINANTS_XBOX_*` settings from your own local environment/configuration if no longer needed. The new launcher does not read them. Revoke any previously exposed client secret with its provider. No existing user configuration or credential store is automatically modified by this source change.

## Verified scope and remaining limitations

Historical Linux x64 verification before launcher authentication was removed ran **46 Rust tests, 6 frontend tests, 16 Python tests, strict Cargo Clippy, TypeScript/Vite, and debug/release native compilation**. A browser preview and native Wayland startup smoke were also exercised. Official Mojang/Fabric/Modrinth JSON metadata verified Minecraft 26.2, Java 25, Fabric Loader 0.20.1 and all seven mod pins without downloading executable artifacts. See [the follow-up report](validation-2026-11-29-continuation.md) and [earlier report](validation-2026-11-29.md) for historical results and exact boundaries. These results do not certify the changed implementation, Windows native execution or real game E2E.

Outstanding: implementation and end-to-end verification of in-game authentication and ownership in the Luminants Fabric Mod; full Minecraft install/launch, real Java runtime acquisition and real 26.1→26.2 migration; signed package distribution; Windows native runtime/package smoke and Linux production bundle installation. Staging has write-ahead journalled recovery for artifact moves but does not atomically cover Java, plan JSON or every possible power-loss failure. No secure automatic launcher updater is certified. The manifest is embedded, so delivering game configuration updates depends on distributing new launcher versions. Do not claim release readiness from offline checks.

The project must not report full production readiness until each acceptance step passes. Automated fixture checks alone do not establish the end-to-end result.

The synthetic stale 26.1 installation plan is deliberately incomplete and cannot launch the game. A 26.1 manifest is a negative policy case under the current 26.2-only validator. No genuine 26.1 installation or compatible legacy mod set was acquired; full legacy migration is still a manual release gate.
