# Luminants Native Fabric Lobby — Minecraft 26.2

Luminants replaces the Minecraft title screen with a native client-side UI using **owo-lib 0.13.1+26.2**, the Minecraft 26.2 GUI extractor and Java 25. This module does not contain a browser, WebSocket-to-JavaScript bridge, React or JCEF. It is separate from the React/Tauri desktop Launcher.

## Requirements and build

- Minecraft Java 26.2, Fabric Loader 0.20.1, Fabric API 0.161.0+26.2.
- **Java 25 JDK** for Gradle compilation. The Launcher-managed Java 25 runtime is a JRE and may not include `javac`.
- owo-lib 0.13.1+26.2 resolved from Wisp Forest Maven and embedded as a Fabric nested mod JAR.
- JavaCV 1.5.11, JavaCPP 1.5.11 and FFmpeg 7.1-1.5.11, with explicit native libraries for Linux x86_64 and Windows x64; the exact JARs and natives are embedded in the Fabric artifact.

Build from `fabric_mod/`:

```bash
JAVA_HOME=/path/to/jdk25 ./gradlew test
JAVA_HOME=/path/to/jdk25 ./gradlew clean build
JAVA_HOME=/path/to/jdk25 ./scripts/package_launcher.sh
```

The Gradle build requires **neither Node.js nor pnpm**. `package_launcher.sh` rebuilds the mod, checks the JAR payload, embeds it at `launcher/src-tauri/resources/luminants-fabric.jar`, and refreshes SHA-512, size and revision in `launcher/src/assets/manifest.json`. The Launcher binary must subsequently be rebuilt for a release. Do not edit or replace files in a player's managed Minecraft installation manually.

## Runtime architecture

`LuminantsClient` initializes `LobbyRuntime` and shows `LuminantsScreen` after Mojang's title screen. `LobbyRuntime` owns backend session verification, profile/ratings/history, mode selection and the temporary singleplayer test-world service. The Java UI uses these services directly on the Minecraft thread. No Ely.by token or backend credential enters a UI document or a local HTTP server.

`ui/theme/LobbyTheme` adapts the shared `luminants-design-kit` tokens for owo-ui. The native font is Inter (bundled under its OFL license with Cyrillic coverage); the logo is a pre-rasterized transparent image from the canonical SVG. `LuminantsScreen` and `ui/page/LobbyPages` implement Play, Profile, Rating, History, Settings, game-mode selection, connection/reconnect feedback, and the FIND MATCH test-world action.

`rendering/video/VideoBackground` decodes the original 1920×1080, 30 FPS VP9 WebM with JavaCV/FFmpeg on a bounded worker and uploads due frames to a Minecraft `DynamicTexture`. The video is silent and loops; music is a separate Minecraft sound event. A packaged poster is used if decoding fails. Decoded frames are selected using their presentation timestamps, independent of the GUI frame rate. `rendering/player/PlayerPreview` draws a Minecraft `AvatarRenderState` with 3D wide/slim geometry and both layers, without a loaded world. Public Ely.by skin PNGs load on a bounded background executor and are normalized before GPU upload.

Settings stay within the same screen and display on a shared GPU blur layer over the noninteractive background composition, followed by ~12% black shading and sharp UI controls. `SettingsDraft` owns local edits and dirty fields, category reset, Apply and Cancel. `MinecraftOptionsService` remains authoritative for vanilla Options and saves only on Apply. `LobbySettings` persists only Luminants preferences in `config/luminants-ui.json`. Fullscreen changes require keep/revert confirmation with a 12-second deadline. All native UI resources close on screen removal.

The menu FPS override is limited to the title/lobby menu's `FramerateLimitTracker` branch; entering the world resumes vanilla Minecraft FPS behavior. Video uses 30 FPS regardless of a higher UI frame limit. FIND MATCH intentionally creates a uniquely named **new local Superflat world**, Survival, Normal, with no backend match or Elo update. Existing saves are never overwritten.

## Licenses

- owo-lib — MIT (license included by upstream dependency).
- Inter — SIL Open Font License 1.1 (bundled `assets/luminants/font/OFL.txt`).
- JavaCV / JavaCPP wrappers — Apache License 2.0 (upstream license files and third-party notices apply).
- FFmpeg libraries — LGPL components and other third-party license conditions; only default LGPL-enabled artifacts are selected, with no `-gpl` classifier. Verify license obligations and source-offer/distribution notices before publishing release binaries.

## Verification boundaries

Headless checks: `./gradlew test`, `./gradlew build`, JAR inspection, asset checks and `git diff --check`. These do not start Minecraft, Luminants Launcher, or live Ely.by authentication. In-game correctness (font resource loading, rendering order/blur, 3D skin, performance and actual FPS) requires a separate permitted live test and is not claimed by the headless build. Only the Minecraft runtime installed and managed by Luminants Launcher may be used for that later test. Never substitute PrismLauncher or another Minecraft profile.

The canonical design resources live in `luminants-design-kit/DESIGN.md`, `luminants-design-kit/src/styles/luminants.tokens.css`, `assets/settings.jpg` and the project skill `.agents/skills/luminants-owo-ui/SKILL.md` at repository root.
