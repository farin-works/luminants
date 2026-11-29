# Native builds and release packaging

The supported build targets are Linux x86_64 and Windows x64. Use a native host for each target. The documented toolchain is Node 24, pnpm 12.23.0, Python 3.13 and stable Rust; commit and retain both lockfiles. Record `rustc --version`, `node --version`, `pnpm --version` and `python --version` (or `python3`) for each build. Stable Rust and OS libraries are not pinned to byte-identical versions, so these are reproducible build procedures, not a claim of bit-for-bit reproducibility.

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

The debug executable is `src-tauri/target/debug/luminants-launcher` when no alternate Cargo target directory is configured. For production bundles, review the bundled configuration and run:

```bash
pnpm tauri build --bundles deb,appimage
```

Artifacts are normally under `src-tauri/target/release/bundle/deb/` and `appimage/`. The runtime needs WebKitGTK support. Test on supported distributions; an AppImage does not guarantee every desktop or libc combination works.

The launcher runs directly with `pnpm tauri dev`, using the bundled manifest without a mock HTTP server. Offline fixture tests are separate from native startup.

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

The debug executable is `src-tauri\target\debug\luminants-launcher.exe`. For production bundles, review the bundled configuration first, then run:

```powershell
pnpm tauri build --bundles nsis,msi
```

Outputs are normally under `src-tauri\target\release\bundle\nsis\` and `msi\`. The MSI build requires WiX and enabled VBScript support if requested by Tauri; NSIS requires the Tauri NSIS tooling. Follow the [Windows installer guide](https://v2.tauri.app/distribute/windows-installer/) for host prerequisites. Code signing and installer reputation are separate from manifest signature verification.

The launcher runs directly with `pnpm tauri dev` on Windows as well. Windows execution and packaging have not been verified on this Linux host.

## Bundled configuration and startup

The sole game manifest is [`src/assets/manifest.json`](../src/assets/manifest.json). The Rust binary embeds its bytes at compile time. The home artwork is `src/assets/bg.webp`, bundled by Vite. No runtime environment variable, remote manifest service or detached manifest-signature headers are needed. Bundled CDN hostname allowlists and per-mod hash pins are part of the JSON and validated by Rust.

Edit and review the configuration, increment the game release revision when its content changes, run `python3 scripts/verify_remote_pins.py` (metadata only), `python3 scripts/generate_fixtures.py` and all tests. Rebuild and distribute the updated app. The repository does not implement an automatic desktop updater; a secure, preferably signed, distribution/update channel is a separate release requirement. See [bundled configuration](bundled-manifest.md) and [acceptance tests](verification.md).

Never publish an executable bundle as release-ready based only on debug builds or metadata tests: Windows and Linux native execution, Minecraft installation, Java 25 acquisition, real Ely.by login/TOTP/session refresh and authenticated Minecraft launch must be tested separately.
