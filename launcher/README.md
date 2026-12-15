# Luminants Launcher

Native launcher for the managed Luminants Minecraft Java PvP client. Built with Tauri 2, Rust, React, TypeScript and Vite for Linux x86_64 and Windows x64.

The current bundled configuration pins **Minecraft Java 26.2, Fabric Loader 0.20.1 and Java 25** with seven approved third-party Fabric mods and the embedded Luminants client. The launcher handles installation, hash verification, repair, resumable downloads, game process control, runtime settings and last-session diagnostics. It is independent fan software; Minecraft, Mojang and Microsoft are the property of their respective owners.

Ely.by OAuth 2.0 is the primary login method; the existing native Yggdrasil login remains available as a password/TOTP fallback. OAuth runs directly in Rust using the public desktop client `Luminants` (case-sensitive), Authorization Code + PKCE S256, the system browser, and an ephemeral `http://127.0.0.1:<port>/oauth/callback` listener. No backend broker or client secret is required. It requests `account_info minecraft_server_session offline_access`, resolves the authenticated profile through the Ely.by account API, and checks `join`/`hasJoined` before returning a game session. OAuth and Yggdrasil refresh and logout use their respective provider endpoints. Credentials live in the OS secret store. Onboarding stores non-secret consent and flag preferences keyed by the immutable Ely.by UUID. The **authlib-injector 1.2.8** JAR is downloaded and SHA-256-verified as part of game installation/repair, *before* the game becomes READY and without requiring an Ely.by login. Game launch verifies its local copy again, then uses `-javaagent:...=ely.by` and the validated profile identity; it does not download the agent on Play. The launcher needs no Luminants Backend for authentication or installation. This integration has not yet been validated with a real Ely.by account or a live Minecraft session on both operating systems.

## Development

Use the current supported Tauri 2 OS prerequisites, stable Rust, Node.js 24, pnpm 12.23.0 and Python 3.13 (Windows: MSVC and WebView2; Linux: WebKitGTK 4.1 development packages). See [release instructions](docs/release.md).

```sh
pnpm install --frozen-lockfile
pnpm tauri dev
```

No environment variable or separate manifest server is needed. The exact game configuration is stored in **[`src/assets/manifest.json`](src/assets/manifest.json)** and compiled into the native executable. The launcher background is **[`src/assets/bg.webp`](src/assets/bg.webp)**. Edits to either file ship only with a new launcher build. For editing rules and security implications, see [bundled game configuration](docs/bundled-manifest.md).

On application startup, missing or corrupted managed game files **or a missing/corrupt authlib-injector** automatically trigger installation or repair using official Mojang/Fabric and pinned approved HTTPS artifact endpoints. An older, otherwise healthy install is upgraded with the agent by the normal repair path. If the agent is removed while the launcher is already open, Play is blocked and the UI offers Repair instead of downloading in the launch path. **Running development/build/test commands does not initiate a Minecraft download.**

## Validation

```sh
pnpm build
pnpm test
python3 -m unittest discover -s tests -v
cargo test --manifest-path src-tauri/Cargo.toml --locked
cargo fmt --manifest-path src-tauri/Cargo.toml --check
```

Rebuild the client payload and update its SHA-512, size, and revision with `../fabric_mod/scripts/package_launcher.sh` (verified JDK 25). The resulting `src-tauri/resources/luminants-fabric.jar` is included in source control for clean launcher builds. The launcher installs it via the same verified staging and repair transaction as other artifacts; no manual changes to the managed game are needed.

To validate upstream release metadata and the local embedded JAR (without fetching executable JARs), run `python3 scripts/verify_remote_pins.py`. To manually refresh bundled Modrinth pins, use `python3 scripts/update_manifest_pins.py` and review the diff before releasing. The offline negative fixtures in `mock/fixtures/` can be regenerated with `python3 scripts/generate_fixtures.py`.

A browser-only UI smoke test is available via `node scripts/ui-smoke.mjs` with `pnpm preview` running and Chromium/Chrome installed. It is not a real game installation test.

## Launcher behavior

The main action pauses/resumes installation, repairs the game, requests Ely.by login/onboarding, launches or closes Minecraft according to verified state. The settings dialog contains RAM, fullscreen, resolution, Java/JVM options, installation folder, Steam-style launch options (`KEY=value your-command %command% --options`) and account management. The adjacent Diagnostics dialog shows the most recent game stdout/stderr with copying, scrolling and a secondary repair action. A new game launch clears the previous log and redacts the Ely.by access token in captured output.

On resume and during startup, the installer checks local checkpoint data and verifies managed files against the embedded release configuration and official metadata. Deleted or corrupted artifacts can be downloaded again. Existing user resource packs are preserved where allowed. A locally edited installation plan is not an authoritative launch configuration.

## Release

The bundled game configuration changes only through a **new launcher binary**. The repository does not yet implement an automatic desktop updater: a separate trusted update/install mechanism is required to deliver new builds. Do not mistake changed GitHub source code for an update already delivered to users. Protect package integrity through normal application-signing and verified distribution practices.

For real installation/launch tests, acceptance requirements and outstanding security limitations, see [verification](docs/verification.md). Historical validation reports in `docs/` describe previous architectures and are not evidence that the current build has passed full end-to-end testing.
