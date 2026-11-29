# LUMINANTS Launcher

Native Minecraft Java Edition launcher for the managed Luminants PvP client. This repository is under active development; the release definition below has not yet been verified end to end with a licensed Microsoft account on both operating systems.

**Stack:** Tauri 2, Rust, React, TypeScript and Vite. Target environments: Windows x64 and Linux x64. The managed game configuration currently pins **Minecraft Java 26.2, Fabric 0.20.1 and Java 25**. The current frontend consists of one minimal home screen with a bundled background and Russian strings in `src/i18n/ru.ts`.

Luminants Launcher is independent fan software. Minecraft, Mojang and Microsoft are the property of their respective owners. A valid Minecraft Java Edition license is required to use the platform. The launcher manages downloads, integrity verification, repair and local game bootstrap with an isolated local identifier and no Minecraft access token. Account authentication and ownership verification belong in the planned Luminants Fabric Mod and its backend; this integration has not yet been implemented. Local process startup does not establish a verified player identity or license. Online authentication is unavailable without the mod, and servers requiring official online-mode session validation may reject the connection. The full client must not be distributed as ready for authenticated play until the mod implements and verifies these checks.

## Development

Use Node.js 24, pnpm 12.23.0, stable Rust and Python 3.13 for the documented development environment. Install the OS-native [Tauri 2 prerequisites](https://v2.tauri.app/start/prerequisites/), including WebKitGTK 4.1 and D-Bus development libraries on Linux, and the MSVC toolchain and WebView2 on Windows. See [build and package instructions](docs/release.md) for exact commands.

```sh
pnpm install --frozen-lockfile
./scripts/mock_data.sh
```

If port `8765` is already occupied (for example by another local development service), set `LUMINANTS_MOCK_PORT=8766 ./scripts/mock_data.sh`. The script creates a temporary copy with a corrected localhost background URL; actual mod pins remain unchanged. The default remains `8765`.

PowerShell alternative:

```powershell
pnpm install --frozen-lockfile
./scripts/mock_data.ps1
```

No account configuration is required for launcher development. The mock scripts do not load local `.env` files or pass obsolete account configuration to the build subprocess. See [legacy account cleanup](docs/verification.md#legacy-account-cleanup) if you used an older launcher.

The mock helper starts a local HTTP service on port `8765`, exports **`LUMINANTS_DATA=http://127.0.0.1:8765/manifest.json`** for the child Tauri process, and shuts the service down at exit. The same variable must be provided for an ordinary desktop launch; there is no hardcoded fallback URL.

To change the home background during development, replace `src/assets/bg.webp`, run `python3 scripts/sync_mock_background.py`, then restart the local mock server. The launcher intentionally prefers the hash-verified background served by the manifest over the bundled fallback. The sync helper copies the new image to `mock/assets/bg.webp`, updates its SHA-256, bumps the mock revision for rollback safety, and regenerates mock fixtures. It does not download or change Minecraft files.

The localhost manifest contains genuine, immutable artifact URLs, sizes and SHA-512 hashes sourced from the official Modrinth metadata API. It does **not** contain downloaded Minecraft binaries. To refresh these development-only pins explicitly:

```sh
python3 scripts/refresh_mock_manifest.py
python3 scripts/generate_fixtures.py
python3 -m unittest discover -s tests -v
```

`refresh_mock_manifest.py` requires network access, queries only metadata, chooses stable Fabric releases compatible with Minecraft 26.2, and records dependencies in `mock/pins-audit.json`. Re-review all pins before distributing a signed production manifest. Files are never silently updated at runtime to "latest".

To independently check the existing pins against official Mojang, Fabric and Modrinth JSON metadata without changing them or downloading executable artifacts, run `python3 scripts/verify_remote_pins.py` (Windows: `python scripts/verify_remote_pins.py`).

After a **genuine** licensed installation, independently inspect pinned JAR hashes, unknown mods, managed and user resource packs without modifying game files:

```sh
python3 scripts/inspect_installation.py --game-dir "$LUMINANTS_GAME_DIR" \
  --verified-manifest /path/to/previously-verified-signed-manifest.json \
  --save-user-packs /path/outside/game/user-packs-before.json
# Repeat after Repair/update, preserving the original snapshot:
python3 scripts/inspect_installation.py --game-dir "$LUMINANTS_GAME_DIR" \
  --verified-manifest /path/to/previously-verified-signed-manifest.json \
  --before-user-packs /path/outside/game/user-packs-before.json
```

This is a read-only file audit, **not** a substitute for signature verification, successful Minecraft startup or the future in-game ownership verification. Its unit tests contain deliberately synthetic data.

## Verification

```sh
pnpm build
pnpm test
python3 -m unittest discover -s tests -v
cd src-tauri
cargo test --locked
```

Use `pnpm tauri build --debug --no-bundle` for a native compile smoke test without packaging a production release. Automated GitHub Actions workflows are not configured; run checks locally on the supported operating systems. A successful build does not certify native Java runtime installation or the complete game launch; those need separate integration tests on each OS.

The dependency-free `node scripts/ui-smoke.mjs` checks the new home screen at three viewport sizes, verifying the background, logo, primary action, and four social links without overlap. It checks that Telegram, GitHub, YouTube and Discord open through the Tauri opener using exactly permitted destinations, plus a synthetic Tauri install/pause/resume/deleted-files sequence, settings save via IPC, and the adjacent resources panel. Run `pnpm preview` first on `http://127.0.0.1:1421` and provide Chrome through `CHROME_BINARY` if it is not installed at `/opt/google/chrome/chrome`. Screenshots go to the ignored `.qa/screenshots/` directory. The state-to-action decisions are covered by `tests/home-action.test.ts`. These checks never connect to a native installer or download Minecraft.

The main install button shows progress from Rust IPC events: processed bytes, total bytes when known, completed files and a percent only when a reliable denominator exists. During installation it becomes `ПАУЗА`, then `ПРОДОЛЖИТЬ` once Rust has safely stopped the operation. The installer keeps a manifest-bound checkpoint inside the game cache for resuming after a pause, launcher restart or recoverable network failure. On restart it revalidates the signed manifest and recognizable existing data; when all resumable game/cache files have been deleted, it shows `УСТАНОВИТЬ` again. An incomplete/corrupted artifact is checked by hash before use and downloaded again when necessary.

The frontend has a single home screen and two compact dialogs. **Settings** saves memory, fullscreen, resolution, Java path, bounded JVM flags, an optional Quick Play game argument, launcher visibility and game directory (with verified migration). The button beside Play opens **Files and resources** with the local mod list, game/log folders and file repair. The old Downloads, Account and Resource Packs pages and OAuth UI have been removed. The Rust backend retains resource-pack import and cache APIs for future use. Social destinations live in `src/social-links.tsx`, with exact URL permissions in `src-tauri/capabilities/default.json`. Game launch options accept only `--quickPlayMultiplayer`, `--quickPlaySingleplayer` or `--quickPlayRealms` with one validated value; they cannot override the local bootstrap identity or managed paths. JVM arguments are restricted to bounded performance options, rejecting classpath overrides and Java agents. User resource-pack ZIPs are inspected before import so they cannot replace managed packs.

## Release configuration

`LUMINANTS_DATA` is mandatory at application startup, including for installed packages. Release URLs must use HTTPS and deliver a signed, schema-compatible manifest. Embed trusted Ed25519 public keys at build time through `LUMINANTS_MANIFEST_PUBLIC_KEYS` (key-ID/public-key pairs; legacy single key supported). Private signing keys belong solely in trusted release infrastructure. Every publication requires a strictly increasing positive `revisionNumber` when the signed bytes change; key rotation requires a staged launcher release. See [manifest signing](docs/manifest-signing.md) and [release packaging](docs/release.md).

Local development may use an unsigned manifest only over an HTTP loopback address in a debug build. A cached or previously installed game never bypasses manifest verification at startup. Never put OAuth refresh tokens, signing private keys or account credentials in this repository.

For mock error cases and repair instructions, read [mock fixtures](mock/fixtures/README.md). The [original 2026-11-29 validation report](docs/validation-2026-11-29.md) and [follow-up validation report](docs/validation-2026-11-29-continuation.md) record historical checkpoints from before launcher authentication was removed; their test counts and account-related observations do not certify the current implementation. Current release acceptance gates are in [verification notes](docs/verification.md).
