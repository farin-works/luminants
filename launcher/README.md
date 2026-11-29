# Luminants Launcher

Native launcher for the managed Luminants Minecraft Java PvP client. Built with Tauri 2, Rust, React, TypeScript and Vite for Linux x86_64 and Windows x64.

The current bundled configuration pins **Minecraft Java 26.2, Fabric Loader 0.20.1 and Java 25** with seven approved Fabric mods. The launcher handles installation, hash verification, repair, resumable downloads, game process control, runtime settings and last-session diagnostics. It is independent fan software; Minecraft, Mojang and Microsoft are the property of their respective owners.

Account authentication and Minecraft Java ownership verification are planned for the separate Luminants Fabric Mod/backend. The current local launcher identity does not prove Minecraft ownership, and this project is not yet validated as a complete authenticated client.

## Development

Use the current supported Tauri 2 OS prerequisites, stable Rust, Node.js 24, pnpm 12.23.0 and Python 3.13 (Windows: MSVC and WebView2; Linux: WebKitGTK 4.1 development packages). See [release instructions](docs/release.md).

```sh
pnpm install --frozen-lockfile
pnpm tauri dev
```

No environment variable or separate manifest server is needed. The exact game configuration is stored in **[`src/assets/manifest.json`](src/assets/manifest.json)** and compiled into the native executable. The launcher background is **[`src/assets/bg.webp`](src/assets/bg.webp)**. Edits to either file ship only with a new launcher build. For editing rules and security implications, see [bundled game configuration](docs/bundled-manifest.md).

The game installation is downloaded on demand from official Mojang/Fabric and approved HTTPS artifact hosts. Hashes and download sizes remain pinned in the embedded manifest. **Running development/build/test commands does not initiate a Minecraft download.**

## Validation

```sh
pnpm build
pnpm test
python3 -m unittest discover -s tests -v
cargo test --manifest-path src-tauri/Cargo.toml --locked
cargo fmt --manifest-path src-tauri/Cargo.toml --check
```

To validate upstream release metadata only (without fetching executable JARs), run `python3 scripts/verify_remote_pins.py`. To manually refresh bundled Modrinth pins, use `python3 scripts/update_manifest_pins.py` and review the diff before releasing. The offline negative fixtures in `mock/fixtures/` can be regenerated with `python3 scripts/generate_fixtures.py`.

A browser-only UI smoke test is available via `node scripts/ui-smoke.mjs` with `pnpm preview` running and Chromium/Chrome installed. It is not a real game installation test.

## Launcher behavior

The main action installs, pauses/resumes, repairs, launches or closes Minecraft according to the current state. The settings dialog contains RAM, fullscreen, resolution, Java/JVM options, installation folder and Steam-style launch options (`KEY=value your-command %command% --options`). The adjacent Diagnostics dialog shows the most recent game stdout/stderr with copying, scrolling and a secondary repair action. A new game launch clears the previous log.

On resume and during startup, the installer checks local checkpoint data and verifies managed files against the embedded release configuration and official metadata. Deleted or corrupted artifacts can be downloaded again. Existing user resource packs are preserved where allowed. A locally edited installation plan is not an authoritative launch configuration.

## Release

The bundled game configuration changes only through a **new launcher binary**. The repository does not yet implement an automatic desktop updater: a separate trusted update/install mechanism is required to deliver new builds. Do not mistake changed GitHub source code for an update already delivered to users. Protect package integrity through normal application-signing and verified distribution practices.

For real installation/launch tests, acceptance requirements and outstanding security limitations, see [verification](docs/verification.md). Historical validation reports in `docs/` describe previous architectures and are not evidence that the current build has passed full end-to-end testing.
