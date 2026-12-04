---
name: luminants-owo-ui
description: Implement and maintain the Luminants Minecraft 26.2 native lobby, settings overlay and rendering with owo-ui.
---

# Luminants native Fabric UI

Use this skill for any Java UI, startup, settings, video, player preview or input changes in `fabric_mod/`.
Read `AGENTS.md`, `fabric_mod/README.md`, `luminants-design-kit/DESIGN.md`,
`luminants-design-kit/src/styles/luminants.tokens.css`, the relevant Fabric skill,
and the concrete Java and owo-lib sources before editing.

## Runtime and public APIs

- Target **Minecraft 26.2**, **Fabric Loader 0.20.1**, **Java 25**,
  **owo-lib 0.13.1+26.2**; Mojang class names and the modern 26.2 GUI extraction pipeline.
- Resolve `io.wispforest:owo-lib:0.13.1+26.2` from `https://maven.wispforest.io`.
  Use and verify the signatures from the exact `0.13.1+26.2` sources JAR;
  older Yarn tutorials are insufficient evidence.
- `io.wispforest.owo.ui` owns layout, keyboard focus, widget input,
  hierarchy, clipping and animations. Do not recreate a large independent UI toolkit.
- Luminants uses the Minecraft GUI renderer and resource system. Do not load
  embedded Chromium, MCEF, JCEF or any JavaScript/HTML frontend in the Fabric mod.
- Keep gameplay/backend authentication inside the existing Java services.
  UI calls service methods directly on the Minecraft thread; callbacks from
  network threads only publish state, never invoke Minecraft actions themselves.

## Visual source of truth

- Canonical colors: background `#101014`, foreground `#F3F5F8`, accent
  `#FF0058`, muted `#B8BEC8`; use the entire token file for semantic surfaces,
  rank colors, spacing, motion and accessibility.
- Centralize native ARGB, spacing, transition durations and component states
  in the UI theme; don't scatter color constants across pages.
- Preserve the cinematic lobby composition and the logo. Interface text uses
  a licensed font with Cyrillic coverage where the Minecraft font system
  supports it. Pre-rasterize SVG assets during build, never during a render pass.
- `assets/settings.jpg` is the layout reference: narrow centered rows, top
  category navigation, scroll, separator, bottom actions. Use Luminants palette.
  Settings are a lobby tab whose entire previous composition is blurred once
  (GPU) and dimmed with alpha `0.10–0.15`; controls appear afterward, sharp and
  keyboard-accessible. No second interactive lobby tree behind the overlay.
- `Surface.blur(float quality, float size)` must be tested against its actual
  26.2 implementation and extracted drawing layers before relying on it.

## Lifecycle and performance

- Build the component tree once per screen lifecycle, then update changed
  labels or widgets. Keep backend refresh and expensive file/network work off
  the render thread. Avoid per-frame JSON serialization and transient listeners.
- Render animations using elapsed monotonic time, not only 20 TPS ticks.
  Keep lobby FPS independent of the video's 30 FPS and restore game FPS
  after leaving the lobby.
- Video is a dedicated asynchronous WebM decoder with bounded frame ownership,
  PTS scheduling, one GPU upload per presented frame, and deterministic close.
  Preserve full 1080p/30, loop and poster fallback; never stall the UI while
  decoding or copy a finished framebuffer through CPU memory.
- Player preview uses Minecraft's native 3D model rendering with both skin
  layers and classic/slim geometry; it must work before a world exists.
  Validate skin source and release dynamic resources on screen close.
- Opening a world cancels lobby rendering, video, input and pending callbacks.
  Reopening must not leak listeners, queues, textures or decoder threads.

## Settings and validation

- `MinecraftOptionsService` owns vanilla options; `LobbySettings` owns only
  Luminants preferences. UI draft, confirmed baseline and dirty keys are
  distinct. Dragging a slider never calls the persistent options setter.
- Apply once per edited batch with range checks. Cancel discards only the
  draft. Reset category writes defaults into draft. Fullscreen changes need
  timed keep/revert confirmation; ESC closes the active dropdown first.
- Render loading, retry, disconnect and unavailable states from Java backend
  state without overwriting edits currently being made.

## Build, tests and distribution

- Do **not** run Minecraft, Luminants Launcher, `runClient`, live Ely.by auth,
  or modify the Launcher-managed installation when working under a headless
  task restriction. Use Gradle compile/build/test, JUnit, asset checks and
  isolated codec/buffer tests.
- Fabric builds must not require `node`, `pnpm`, Vite, or frontend toolchains.
  Keep the Launcher Tauri/React UI intact; only update its pinned Fabric
  package manifest or dependencies when release packaging actually requires it.
- FFmpeg-related JNI libraries require pinned Windows/Linux x86_64 artifacts
  and license documentation; never assume noncommercial libraries can ship.
- Before reporting success, verify package contents, `git diff --check`,
  compiled JAR and actual test results. Headless tests cannot prove in-game
  visual quality, frame pacing or a real Ely.by session.
