# Validation and release gates

Do not mark a scenario successful merely because a fixture or interface rendered it. The full client requires Mojang distribution endpoints, Fabric, a Java 25 runtime, Modrinth artifacts, a registered Microsoft OAuth application and an account owning Minecraft Java Edition.

## Local verification commands

```sh
pnpm install --frozen-lockfile
pnpm build
python3 -m unittest discover -s tests -v
pnpm test
cd src-tauri && cargo test --locked
```

Run `python3 scripts/verify_remote_pins.py` from the launcher root for a separate online metadata-only check (Windows: `python scripts/verify_remote_pins.py`). It compares official Mojang, Fabric and Modrinth JSON with pinned versions, dependency constraints, sizes and hashes; it does not download the actual artifacts. CI runs the offline fixture suite, frontend build and tests, Rust tests and formatting, and debug native compilation on Linux and Windows. CI is not a signing or release deployment job.

Run `LUMINANTS_DATA=` followed by a debug launcher smoke check to verify fail-fast. Running with a localhost manifest only verifies unsigned-debug behavior; it must fail in a release build. Running with an unavailable server must leave Play disabled.

The mock supervisor supports `--serve-only` without starting Tauri or accessing the credential vault. Python tests exercise the real loopback HTTP server, occupied-port rejection, fixture generation, and preservation of source manifest bytes at the default port. See [fixture instructions](../mock/fixtures/README.md). CI also parses the native wrapper on each host; syntax checks do not establish successful Windows GUI execution.

## Manual end-to-end acceptance

1. Provision a separate, empty install directory with no existing Minecraft data. Provide an HTTPS signed manifest and build with the corresponding trusted public key.
2. Launch on Linux x64 and Windows x64, verify downloaded background image digest and correct init errors when offline.
3. Complete the separate Microsoft OAuth checklist below before attempting game launch. Use a licensed account and the approved public client registration.
4. Install the exact Minecraft 26.2 Fabric Java 25 build and seven mod JARs. Verify all library/asset/native hashes and observe actual download progress. The main button must show the current stage's percent (only if known), processed/total size, and switch to `ПАУЗА` while installing.
   - Pause mid-transfer and confirm no download continues after reaching `ПРОДОЛЖИТЬ`; continue and verify hashes. A Range/If-Range resume is permitted only with valid partial metadata, a strong ETag and a matching response; otherwise restart the affected artifact safely.
   - Pause, close the launcher, restart it and confirm the resumable state survives without another installation from scratch. Also force-close during a download and restart, then validate the cached partials.
   - Disconnect the network during an active download, restore connectivity and confirm the continue/retry action; reject stale manifests and unverified artifacts.
   - While paused, delete every downloaded/installed game and cache artifact in a throwaway installation directory and confirm the primary action changes to `УСТАНОВИТЬ` after focus/refresh. Never perform this test against a player's existing game installation.
   - Verify that losing or corrupting a single partial file only redownloads that file, and existing verified cache and unrelated user resource packs are preserved.
5. Launch real Minecraft from a path containing spaces. Verify the title screen, signed-in profile and clean process termination. Reopen the launcher and repeat.
6. Corrupt a test mod JAR. Verify download repair replaces it and unknown JARs move into an out-of-instance quarantine before next launch, without destroying a user's resource packs.
7. Test update from locally installed 26.1 to signed 26.2, failed mid-install recovery, managed resource pack updates, user pack persistence and manifest rollback refusal. Test rejection of lower `revisionNumber`, different signed bytes at the same number, missing/unknown key ID and wrong signature; accept identical bytes at the same revision and a valid higher revision. Verify the old/new key overlap and removal with separately built launchers as described in [manifest signing](manifest-signing.md).
8. Test restricted JVM arguments, malicious symlinks, unsafe external URLs, invalid signatures, unrecognized schema, invalid fields and denied host redirects.
9. Check native window controls, visibility and overflow at minimum 900 × 620 and 1200 × 760 on both OSes, including reduced-motion settings.

**Evidence required for release:** real installation and game process logs with credentials redacted; native platform test results, Windows signed packages, Linux package smoke, OAuth app registration, production signing key and manifest, code signing if required, updater/signing policy and an approved client distribution plan.

## Microsoft OAuth manual acceptance (each OS)

Use a dedicated test OS user, installed build, registered callback and real licensed test account. This procedure requires user authorization; do not perform it in ordinary automated CI.

- [ ] Verify the system browser opens the Microsoft consumer authorization page and the exact localhost callback returns to Luminants. Complete sign-in and confirm the correct Minecraft username/UUID and ownership. No client secret is needed.
- [ ] Cancel consent, occupy port 4528, and try a wrong redirect in a separate test registration; confirm a clear failure and that no new account is accepted. Test an account without Java entitlement or without a Java profile and confirm Play remains unavailable.
- [ ] Confirm only the launcher-specific credential entry exists in the native vault; inspect entry metadata without viewing or recording its secret. Check frontend state, IPC, config files and redacted logs for absence of tokens and callback codes.
- [ ] Close the launcher completely and reopen under the same OS user. Confirm fresh token exchange and ownership/profile verification restore the same account. Exercise refresh of an expiring session and confirm subsequent restart works.
- [ ] Lock or make the Linux Secret Service unavailable, or reproduce a controlled Windows vault access failure. Confirm no plaintext token file appears, sign-in cannot accept an unsaved session, startup reports a recoverable warning and failed deletion does not claim successful logout. Restore vault availability and retry.
- [ ] Sign out, confirm the launcher-specific vault entry is removed, restart and verify signed-out state. Browser Microsoft cookies may remain. Revoke consent separately if testing revoked credentials, then confirm recovery fails safely and interactive sign-in is required.

Do not capture callback URLs or raw credential records in evidence. See [registration and vault behavior](microsoft-app-registration.md).

## Verified scope and remaining limitations

The latest local Linux x64 verification ran **46 Rust tests, 6 frontend tests, 16 Python tests, strict Cargo Clippy, TypeScript/Vite, and debug/release native compilation**. A browser preview checked two sizes, reduced motion, and synthetic Tauri IPC states; a native Wayland debug smoke served the local manifest and checked its image without opening a user credential vault. Missing and invalid `LUMINANTS_DATA`, a release without trusted public keys and frontend/native binary credential leak checks were also exercised. Official Mojang/Fabric/Modrinth JSON metadata verified Minecraft 26.2, Java 25, Fabric Loader 0.20.1 and all seven mod pins without downloading executable artifacts. These tests are **not** real account or game E2E. See [the follow-up report](validation-2026-11-29-continuation.md) for commands, results and exact boundaries. The older [validation report](validation-2026-11-29.md) is a historical checkpoint. Git metadata were absent from the local project, so commit provenance cannot be established. The existence of the GitHub Windows CI workflow does not imply that Windows CI ran.

Outstanding: real OAuth, actual Linux/Windows vault operations and token rotation on restart; full Minecraft install/launch, real Java runtime acquisition and real 26.1→26.2 migration; actual production HTTPS signed endpoint, protected keys and signed package distribution; Windows native runtime/package smoke and Linux production bundle installation. Staging has write-ahead journalled recovery for artifact moves but does not atomically cover Java, plan JSON, OS vault or every possible power-loss failure. The local revision floor can be altered by an attacker controlling local app data. No secure automatic launcher updater or multi-process credential coordination is certified. The runtime manifest URL still must be explicitly provisioned for installed packages. Do not claim release readiness from offline checks.

The project must not report full production readiness until each acceptance step passes. Automated fixture checks alone do not establish the end-to-end result.

The synthetic stale 26.1 installation plan is deliberately incomplete and cannot launch the game. A 26.1 manifest is a negative policy case under the current 26.2-only validator. No genuine 26.1 installation or compatible legacy mod set was acquired; full legacy migration is still a manual release gate.
