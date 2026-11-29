# Luminants Launcher — local validation on 2026-11-29

This is a historical development checkpoint from before the desktop launcher authentication removal. Its account-related observations and test counts describe the earlier implementation only. See [current verification](verification.md) for the present scope and release gates. It does **not** claim that a licensed Minecraft client has been installed or launched.

## Completed checks (Linux x86_64)

| Check | Result |
| --- | --- |
| `pnpm build` (strict TypeScript + Vite) | PASS |
| `pnpm test` | PASS — 5 tests |
| `python3 -m unittest discover -s tests -v` | PASS — 5 tests |
| `cargo check --locked --offline` | PASS |
| `cargo test --locked --offline` | PASS — 22 tests (after backend fixes) |
| `pnpm tauri build --debug --no-bundle` | PASS — real Linux x64 executable |
| Native startup without `LUMINANTS_DATA` | PASS — nonzero exit (2), missing-variable error (current build) |
| Native debug app against isolated unsigned localhost manifest | PASS — app stayed running, fetched manifest and verified background (both HTTP 200) |
| Browser layout checks for six pages at 1200×760 and 900×620 | PASS — no JS runtime exceptions or horizontal overflow in Chrome |
| Frontend secret leakage scan | PASS — local OAuth secret absent from built frontend distribution |

The native localhost smoke ran with a temporary isolated XDG config/data/cache directory and a debug-only mock on port `8766`; it did not install Minecraft or write into the normal user game directory. The native window reported one GTK warning (`gtk_window_set_titlebar() called on a realized window`), without an observed startup failure. Full native UI interaction was not inspected in this smoke.

The latest validation pass also confirmed that the local Git-ignored `.env` is owner-readable only (`0600`), its configured public Microsoft app ID and redirect URIs match the supplied development registration, and the provided confidential client secret does not appear in compiled frontend HTML/CSS/JS. The native OAuth implementation uses PKCE without a client secret and keeps player tokens in Rust memory only. Real Microsoft sign-in was not attempted.

Backend improvements verified by focused unit tests include rejecting injected JVM/classpath arguments, preserving safe user resource packs while rejecting executable entries, cancellable downloads, exact Java 25 validation, repeatable quarantine, and staging/rollback of changed game artifacts on promotion failure. The UI exposes validated launch resolution, fullscreen mode, RAM and bounded JVM options, and requires Microsoft sign-in before using Play on a verified installation. This pass rebuilt the Linux x64 native debug executable after the changes and did not download Minecraft.

The standard port `8765` is occupied on this development host by a local Chat On Steroids service returning HTTP 401. Start the normal development launcher with an **explicit port override**:

```bash
LUMINANTS_MOCK_PORT=8766 ./scripts/mock_data.sh
```

This builds an isolated copy of the mock manifest with the correct background URL; all seven Modrinth artifact versions, sizes and hashes remain unchanged. The default port is still `8765` for other environments.

## Implemented but not end-to-end proven

The Rust engine implements Mojang 26.2 metadata resolution, Fabric loader/profile, Java 25 provisioning, hash-pinned game files/assets/mods, native library extraction, controlled quarantine, repair, cancellation, staged replacement of changed artifacts with best-effort rollback, and process launch. Microsoft authentication implements public-client OAuth code+PKCE, Xbox token exchanges, entitlement/profile checks and in-memory refresh. The application has six integrated React views, typed Tauri IPC/events and native window controls.

Still outstanding for release: an actual licensed Microsoft login and Minecraft game launch, Windows native build and runtime smoke, signed production manifest and key management, rollback-resistant revision policy, transactional publication covering Java and the entire installation plan, concurrent/range-resumable downloads, persistent secure token storage, complete child-process log capture and live remote update polling. Staging uses per-artifact renames and best-effort rollback; it is not a crash-proof database transaction. The local GUI smoke verifies startup and manifest/background loading only. Do not distribute this as a finished production launcher without closing and testing these gaps.
