# Luminants Launcher — follow-up validation (2026-11-29)

This report records checks actually executed against an earlier working source, before desktop launcher authentication was removed. Account-related observations and test counts are historical; see [current verification](verification.md) for present scope and release gates. It is a development checkpoint, **not** a production acceptance certificate. No Minecraft client/mod binaries were downloaded, no licensed Microsoft account was used, and the Minecraft process was not started during this validation.

## Environment and provenance

- Host: Linux x86_64 (Wayland), Rust stable, Node 24, pnpm 12.23.0, Tauri 2, WebKitGTK.
- Project path: `/projects/luminants/launcher` (host-native path `/home/arkfarin/Projects/luminants/launcher`). No `.git` metadata was present in the selected folder; branch, commit and changed-file provenance could not be established. No applicable AGENTS.md or local `/skills` package was found.
- Existing owner-only `.env` with Microsoft public app ID and registered callback was checked without emitting its confidential contents. Build frontend assets were checked for the absence of the sensitive client secret. **The previously shared client secret must be rotated by its owner**; public desktop PKCE does not require it.

## Confirmed offline and metadata-only checks

| Check | Observed result |
| --- | --- |
| `pnpm build` (strict TypeScript + Vite) | PASS |
| `pnpm test` | PASS — 6 frontend state tests, including native 0..100 progress units |
| `python3 -m unittest discover -s tests -v` | PASS — 16 mock, fault and read-only installation-inspector tests |
| `cargo fmt --all -- --check` | PASS after formatting |
| `cargo check --locked --offline` | PASS |
| `cargo test --locked --offline` | PASS — 46 Rust fixture/unit tests (including local plan vs official metadata, Windows Java argument-file encoding) |
| `cargo clippy --locked --offline --all-targets -- -D warnings` | PASS — strict linting |
| `pnpm tauri build --debug --no-bundle` | PASS — native Linux x64 executable generated |
| `pnpm tauri build --no-bundle` | PASS — Linux x64 optimized release compilation; not a signed distributable |
| `python3 scripts/verify_remote_pins.py` | PASS — official metadata and immutable pins for Minecraft 26.2 / Java 25 / Fabric 0.20.1 and all 7 mods |
| `node scripts/ui-smoke.mjs` | PASS — 10 preview layouts, reduced-motion, 7 synthetic launcher action states, Retry IPC fixture |
| Legacy debug binary without manifest URL configuration | PASS — exits 2 before UI |
| Legacy debug binary with disallowed HTTP configuration | PASS — exits 2 before UI |
| Legacy release binary without trusted manifest signing key | PASS — exits 2 before UI |
| Credential leak check against `dist` and debug/release Linux executables | PASS — no matching local confidential client secret detected; private contents not emitted |

The Modrinth verification checks the pinned version ID, the declared Fabric and Minecraft compatibility, the exact download URL, artifact size, SHA-512, and declared required mod dependencies. This **does not** prove runtime mod interaction, authenticity of a newly compromised upstream metadata API, or successful game startup.

The Rust suite uses isolated synthetic HTTP fixtures to exercise bounded parallel downloads, verified cached bytes, secure Range resume/restart, cancellation, corrupt files, atomic staging, rollback, a quarantine conflict, key selection and manifest revision checks, password-less credential storage abstraction, migration safety, JVM option validation, and redaction. Those fixtures are clearly labeled synthetic and do not claim successful Minecraft installs.

## Native Linux window smoke

The then-current Tauri debug binary was launched on Wayland with the legacy localhost manifest bootstrap, isolated XDG configuration/data/cache and deliberately unavailable D-Bus Secret Service (preventing access to a user's existing vault). An isolated Python mock supervisor returned **HTTP 200** for the manifest and pinned `.webp` background. The native process remained alive throughout the controlled smoke window; `timeout` exit 124 indicates planned termination, not a proven crash. GTK emitted a non-fatal `gtk_window_set_titlebar() called on a realized window` warning. No install, sign-in, or Minecraft launch command was issued. Browser screenshots are in ignored `.qa/screenshots/`.

## Remaining release gates

1. Real Microsoft user authorization, Xbox/XSTS approval, Java Edition entitlement, vault lock/unlock and refresh/logout on **both** Windows and Linux. A valid Entra registration alone does not guarantee the Minecraft service authorizes the client.
2. Actual Java 25 runtime installation, Fabric libraries, seven JARs, Minecraft client/assets/natives download, successful game process startup, clean shutdown, a second launch and full repair/update E2E with a legitimately licensed account.
3. A trusted application distribution/update channel, reviewed embedded configuration and approved artifact CDN hosts. The remote manifest service and its signing keys described in this historical report were removed in the current architecture.
4. Windows native runtime and installer smoke, Linux production package installation smoke, reduced-motion verification inside the native WebKitGTK window, process diagnostics under real Minecraft and full test of X11/Wayland differences.
5. Stronger attacker model: the local manifest revision floor is writable by the local OS user; even with journalled artifact recovery, full durability under power loss or malicious concurrent filesystem mutation is not guaranteed. Secure multi-process OAuth account changes, remote update polling, automatic cross-release app updater and crash-proof Java+plan publication remain separate work.

For current build instructions see [release.md](release.md) and [bundled-manifest.md](bundled-manifest.md). The old launcher authorization setup is retired. The original [2026-11-29 report](validation-2026-11-29.md) is a historical earlier checkpoint and includes now-superseded implementation limitations.

## Mock supervisor follow-up

The Bash and PowerShell helpers now delegate loopback serving to one Python supervisor, eliminating the separate port-probe/start race. A selected manifest can be served without starting Tauri. Eight Python tests passed on Linux, including HTTP-only fixture retrieval, occupied-port rejection, deterministic default-port bytes, refusing a nonempty destination and generated negative/stale-plan fixtures. Bash syntax passed. PowerShell was unavailable on this host; the Windows CI syntax step and runtime remain unexecuted here. The legacy-plan case is synthetic and the 26.1 manifest intentionally violates current version policy; neither proves real migration. No release-checks ZIP was found in the bounded project-parent search. No actual game, vault, or sign-in was invoked during these checks.

## Integrated follow-up source changes

- `main.rs` (historical behavior, now replaced): previously revalidated remote manifests before install, Repair and Play. Current builds verify the embedded manifest and installed artifacts instead. Previously saved launch plans are compared with freshly resolved official Mojang/Fabric metadata before reporting READY, rejecting arbitrary locally edited classpaths or JVM/game arguments. Restore the original Java UI window even if process logging fails. Reject copying a bad game directory and preserve its original configuration. Windows migration/size traversal checks reject reparse points.
- `App.tsx` and `launcher.ts`: fix 1% displaying as 100% (Rust IPC percent uses 0–100), add Check for updates, display prior Repair failure while preserving an independently verified READY build. Current builds use the bundled `src/assets/bg.webp` image; the older remote-background check described here has been removed.
- On Windows, the Java launcher uses an ephemeral Java 25 `@argfile` for the potentially long approved classpath/JVM parameters; **tokens are not written into that file**. Encoding is unit-tested but Windows process startup still requires native E2E.
- `scripts/inspect_installation.py` and `tests/test_inspect_installation.py`: integrate the useful read-only oracle from the earlier external Integration Kit concept, aligned with the Rust manifest's exact seven-mod IDs, filenames, SHA-512/size fields and user resourcepack rules. It performs no download, installation, quarantine or game launch. The generic external ZIP release verifier was **not** blindly merged because its channel/loader/URL policies differ from the actual stricter Rust contract.
- Linux native compilation and smoke were rerun after integration. No real game binaries were downloaded.
