# Native builds and release packaging

The supported build targets are Linux x86_64 and Windows x64. Use a native host for each target. The commands below match the CI toolchain (Node 24, pnpm 12.23.0, Python 3.13, stable Rust); commit and retain both lockfiles. Record `rustc --version`, `node --version`, `pnpm --version` and `python --version` (or `python3`) for each build. Stable Rust and OS libraries are not pinned to byte-identical versions, so these are reproducible build procedures, not a claim of bit-for-bit reproducibility.

## Linux (Ubuntu 24.04 x64)

Install Node 24, pnpm 12.23.0, Python 3.13 and Rust through their supported installers, then install the native dependencies:

```bash
sudo apt-get update
sudo apt-get install -y libwebkit2gtk-4.1-dev build-essential curl wget file libxdo-dev libssl-dev libayatana-appindicator3-dev librsvg2-dev patchelf libdbus-1-dev pkg-config
rustup default stable
pnpm install --frozen-lockfile
pnpm build
pnpm test
python3 -m unittest discover -s tests -v
(cd src-tauri && cargo test --locked)
pnpm tauri build --debug --no-bundle
```

The debug executable is `src-tauri/target/debug/luminants-launcher` when no alternate Cargo target directory is configured. For production bundles, provide the real public configuration as described below and run:

```bash
pnpm tauri build --bundles deb,appimage
```

Artifacts are normally under `src-tauri/target/release/bundle/deb/` and `appimage/`. The runtime needs WebKitGTK support and a compatible unlocked desktop Secret Service for persistent authentication. Test on supported distributions; an AppImage does not guarantee every desktop or libc combination works.

For an isolated HTTP-only mock server use `./scripts/mock_data.sh --serve-only` (set `LUMINANTS_MOCK_PORT` or `LUMINANTS_MOCK_FIXTURE` as needed). Without the flag the script starts Tauri dev, which can access the OS vault during initialization; use a dedicated test user. Neither mode is a production package test.

## Windows (Windows 10/11 x64)

Install [Visual Studio Build Tools](https://visualstudio.microsoft.com/downloads/) with Desktop development with C++ and a Windows SDK, Microsoft Edge WebView2 Runtime, Node 24, pnpm 12.23.0, Python 3.13 and rustup. In PowerShell from the project root:

```powershell
rustup default stable-x86_64-pc-windows-msvc
pnpm install --frozen-lockfile
pnpm build
pnpm test
python -m unittest discover -s tests -v
Push-Location src-tauri
cargo test --locked
Pop-Location
pnpm tauri build --debug --no-bundle
```

The debug executable is `src-tauri\target\debug\luminants-launcher.exe`. For production bundles, set the real public configuration first, then run:

```powershell
pnpm tauri build --bundles nsis,msi
```

Outputs are normally under `src-tauri\target\release\bundle\nsis\` and `msi\`. The MSI build requires WiX and enabled VBScript support if requested by Tauri; NSIS requires the Tauri NSIS tooling. Follow the [Windows installer guide](https://v2.tauri.app/distribute/windows-installer/) for host prerequisites. Code signing and installer reputation are separate from manifest signature verification.

For an HTTP-only mock server run `powershell -NoProfile -File scripts/mock_data.ps1 -ServeOnly` from the project root (or `pwsh -NoProfile -File scripts/mock_data.ps1 -ServeOnly`). The wrapper returns the Python supervisor's exit status. Windows execution and packaging have not been verified on this Linux host.

## Release configuration and startup

Before building production bundles, export the following **public** values in the build environment (shell `export NAME=value` on Linux, `$env:NAME = 'value'` on Windows):

| Variable | Required value |
| --- | --- |
| `LUMINANTS_MICROSOFT_CLIENT_ID` | Approved personal-account public application GUID. |
| `LUMINANTS_MICROSOFT_REDIRECT_URI` | Registered native callback, normally `http://localhost:4528/microsoft/callback`. |
| `LUMINANTS_MANIFEST_PUBLIC_KEYS` | Real trusted key IDs and 64-hex Ed25519 public keys, e.g. `key-id=<public-key>`, comma separated for rotation. |
| `LUMINANTS_ASSET_HOSTS` | Comma-separated approved HTTPS background/resource-pack host names; no wildcard. |

Use actual approved values, never the illustrative placeholders. Changing embedded configuration warrants a clean native rebuild if Cargo has not invalidated the old build. The private signing key must stay in isolated release infrastructure; it is not needed to compile or bundle the launcher. See [manifest signing](manifest-signing.md) for signing the exact response bytes, headers, positive monotonic `revisionNumber`, and staged key rotation.

`LUMINANTS_DATA` is a **runtime** variable; the package does not embed a default manifest URL. Configure the real HTTPS endpoint in the installed process environment. For example, after setting `LUMINANTS_DATA` to your actual release URL, start the installed launcher from that shell (Linux `luminants-launcher` if installed on PATH, or execute the AppImage; Windows invoke the installed `.exe` by its full path with PowerShell `&`). A desktop shortcut or Start menu launch must inherit the configured environment; configuring it only in a build shell is insufficient. Packaging by itself does not provision this environment for end users. A release distribution must provide a documented launch configuration or a trusted deployment mechanism.

Before publishing any artifact, run the metadata-only `python3 scripts/verify_remote_pins.py` (Windows: `python scripts/verify_remote_pins.py`), review all pins and the release manifest, sign the exact deployed bytes, verify the signed response, and complete both-platform [acceptance tests](verification.md). CI intentionally performs debug compile-only checks and never generates substitute production signing keys or uses account secrets. No Windows package, Linux production bundle, code signing, approved production endpoint or full game launch is certified by those checks.
