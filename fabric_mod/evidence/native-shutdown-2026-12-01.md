# Minecraft 26.2: native shutdown investigation (2026-12-01, CachyOS)

## Repro environment

- Minecraft Java 26.2, Fabric Loader 0.20.1, JRE 25, Luminants 0.1.0.
- MCEF Modern **0.3.3+mc26.2.jcef146.0.10**, JCEF 146.0.10.
- NVIDIA RTX 3060 Laptop (`prime-run`), MangoHud, Linux CachyOS, Umbriel/Xwayland.
- Launcher-managed baseline: `/home/arkfarin/.local/share/cc.luminants.launcher/game/`.
- Experimental variations used `/tmp/luminants-native-repro/game`, copying `config/` and `mods/` with immutable assets/libraries/runtime linked to the installed game. Neither Ely.by credentials nor real access tokens were used: `--accessToken 0` and a synthetic test profile. Real Ely.by login/production servers are outside this regression test.
- Window close used `umbriel msg window-close` (normal Xwayland WM close request). Current Umbriel binds **`Mod+Q`**, not `Alt+F4`, to `window-close`: synthetic Alt+F4 did not close the window. The bound **`Mod+Q` keyboard event**, delivered through Linux uinput (`ydotool`), was also tested and did close Minecraft cleanly. The Minecraft window-close code path is the same regardless of the keybind.

## Native cores, redacted

**Original PID 2973** (2026-11-30 22:22 local), SIGABRT, TID **3206** (`mangohud-gpufd`):

```text
#0 pthread_kill       libc.so.6
#1 raise              libc.so.6
#2 abort              libc.so.6
#3-8 glibc heap/thread teardown
```

The original process had both `libMangoHud.so` and `libcef.so` mapped, but that does not imply either library originally corrupted memory.

**Reproduced PID 11370** (2026-12-01 17:29 local), SIGABRT, TID **11638**:

```text
#0 pthread_kill           libc.so.6
#1 raise                  libc.so.6
#2 abort                  libc.so.6
#3-5 allocator checks     libc.so.6
#6-9                      libMangoHud_opengl.so
```

This is the repro with the unchanged managed game, MCEF browser created, `prime-run` and MangoHud. Its final stderr was `free(): invalid pointer`, wrapper exit status **134**. New core recorded by `coredumpctl`.

**Reproduced PID 14722** (2026-12-01 17:31 local), SIGABRT, TID **14909**:

```text
#0 pthread_kill           libc.so.6
#1 raise                  libc.so.6
#2 abort                  libc.so.6
#3-5 allocator checks     libc.so.6
#6 libMangoHud_opengl.so + 0x5007f
#7 libMangoHud_opengl.so + 0x4f58e
#8 libMangoHud_opengl.so + 0xe6b9b
#9 libMangoHud_opengl.so + 0x27e5c9
```

The last stderr was `free(): double free detected in tcache 2`, exit **134**. This experiment removed `luminants.jar` only from the isolated test mods and did **not** initialize the JCEF browser. MangoHud/OpenGL crashes even without the Luminants UI browser; this separates the native overlay failure from Luminants browser ownership.

A previous unrelated-looking core **110128** had a JVM `VMError::report_and_die` on the Render thread, instead of an abort from the MangoHud threads. This evidence does not determine its original cause; do not treat it as the same failure without new evidence.

## Actual shutdown comparisons

| Game profile | GPU/overlay | Browser | Close | Code and core |
|---|---|---|---|---|
| Installed managed game | `prime-run` + MangoHud | Yes | Compositor close | **134**, core 11370 |
| Installed managed game | `prime-run`, no MangoHud | Yes | Compositor close | **0**, no new core |
| Installed managed game | `prime-run`, no MangoHud | Opened then ESC → vanilla | Compositor close | **0**, no new core; loopback UI server socket closed after ESC |
| Isolated no-Luminants mod | `prime-run` + MangoHud | No browser created | Compositor close | **134**, core 14722 |
| Isolated no-Luminants mod | Intel iGPU + MangoHud | No browser created | Compositor close | **0**, no new core |
| Isolated **patched** Luminants jar | `prime-run`, no MangoHud | Yes, JCEF initialized | Compositor close | **0**, no new core |
| Isolated **patched** Luminants jar | `prime-run`, no MangoHud | Yes, JCEF initialized | UI-equivalent authorized `POST /api/action` `{type:exit}` | **0**, no new core; bridge returned `HTTP 200` |
| Isolated **patched** Luminants jar | `prime-run`, no MangoHud | Yes, JCEF initialized | Real virtual keyboard **Mod+Q** configured for `window-close` | **0**, no new core |

The clean exit status was captured from the wrapper that waited for Java; mere disappearance from the process list was not counted as code 0.

## Code paths and fixes

- `src/main/java/org/luminants/client/LuminantsScreen.java:41-79`: repeated `init()` could register multiple async callbacks until browser creation; a `browserInitializationPending` guard, active-screen/disposed checks, and local temporary instance now ensure one browser and safe failure cleanup on the game thread.
- `LuminantsScreen.java:141-158`: `removed()` is idempotent, closes MCEFBrowser and LocalUiServer, and releases the server even if browser disposal throws.
- `LuminantsClient.java:55-68` plus `mixin/MinecraftShutdownMixin.java:10-17` and `luminants.mixins.json:5`: the Minecraft 26.2 window-close path is `runTick() -> Window.shouldClose() -> stop()`. A `stop` HEAD Mixin closes the active lobby on the render thread before MCEF Modern's later `CLIENT_STOPPING` disposal of CefApp. The UI `exit` uses the same `Minecraft.stop()` route. No unsafe JCEF calls from arbitrary threads; no blocking joins on the render thread.
- `LuminantsClient.java:37-39`, `LobbyRuntime.java:405-409`, `LocalUiServer.java:294-297`: the runtime/WebSocket and loopback HTTP server shutdown paths remain part of client stopping. Browser/local server cleanup is now earlier.
- Audit used installed `mcef-modern` 0.3.3 Java bytecode and corresponding API. The current project is [DimasKama/mcef-modern](https://github.com/DimasKama/mcef-modern) for [the exact 26.2 release](https://modrinth.com/mod/mcef-modern/version/FOXbUPNd). Historical `montoyo/mcef` shutdown rules were not assumed compatible.
- The `launcher/src-tauri/src/main.rs` capture now timestamps every physical stdout/stderr line, includes token redaction; `engine.rs` redacts named credentials, and `launcher/src/diagnostics.ts` reconstructs Log4j XML events for the colored `DiagnosticsPanel.tsx` UI with level/stream filters. Raw stream names remain in the diagnostic file for correct provenance but are not repeated on each visible Log4j continuation line.
- Fabric JAR was packaged in Launcher `src-tauri/resources/luminants-fabric.jar`, manifest revision `luminants-26.2-005`, SHA-512 and size verified. New binaries and installation repair are needed for the currently installed managed game to receive these files.

## Diagnosis and containment

The validated trigger for the heap corruption crash is **MangoHud combined with NVIDIA PRIME/OpenGL** on this machine. `libMangoHud_opengl.so` is in the aborting thread's native stack, and reproduction persists without the Luminants/JCEF browser. The internal allocation originally corrupted (MangoHud, NVIDIA driver interaction or their combination) is not symbolized to a C++ source line, so this last detail remains unresolved.

The minimal safe working launch option is **`prime-run %command%` without MangoHud** for this Minecraft instance; it exited **0** with no new core, retaining GPU offload and Java/JCEF. This is a workaround for a third-party native crash, not a Java `Runtime.halt`, suppressed glibc heap check, or forced process termination. The Fabric patch fixes separate real browser ownership/shutdown races, without pretending to repair MangoHud's allocator failure.

## Verification

- MCEF/Fabric: `./gradlew test build --no-daemon` — passed, packed JAR contains new mixin class and config.
- Launcher: `pnpm test` — 42 passed; `pnpm build` — passed; `cargo test --manifest-path src-tauri/Cargo.toml --locked` — 72 unit + 1 integration passed; `cargo fmt --manifest-path src-tauri/Cargo.toml --check` — passed; `cargo build --locked --bin luminants-launcher` — passed; `git diff --check` — passed.
- The automated tests above are supplementary. Actual Minecraft window closes, exact exit status, and `coredumpctl` output are the decisive checks.
- Do not commit core files, HotSpot crash reports, command-line dumps, or session tokens: native dump metadata may contain Ely.by launch credentials.
