# Luminants — instructions for coding agents

This file applies to the **whole repository**. Read a nearer `AGENTS.md` when present; directory rules add detail but never override the common brand, security, or source-of-truth rules here.

## 1. Read before editing

1. Inspect `README.md` and the relevant component README before proposing changes.
2. Identify **which product surface** the task touches (`launcher/`, `fabric_mod/`, `backend/`, `server/`, `luminants-design-kit/`, `temps/`, `preview/`, or a future module).
3. For any UI, read `luminants-design-kit/DESIGN.md` and `luminants-design-kit/src/styles/luminants.tokens.css`. For launcher UI, also read `luminants-design-kit/LAUNCHER.md`.
4. Use existing architecture and code first. Do not treat historical prompts (`assets/launcher.md`) or HTML previews as proof of shipped functionality.
5. Check `git status` and preserve changes already made by the user.

## 2. Skills: select by directory **and** task

Skills are instructions, **not an automatic plugin runtime**. Before implementing, auditing, or refactoring, locate applicable `SKILL.md` files in the owning directory and **read their contents**, including referenced files only as needed. An agent must not merely list a skill name and claim it was used.

| Working area | Local skill catalogue | Example routing |
|---|---|---|
| `backend/**` | `backend/.agents/skills/<skill>/SKILL.md` | Go: `go-skills-router` when scope spans concerns, else direct `go-api-design`, `go-database`, `go-concurrency-review`, `go-security-audit`, `go-test-quality`; PostgreSQL: `supabase-postgres-best-practices`; Redis: `redis-core`/`redis-security`; Docker: `docker-compose-patterns` |
| `launcher/**` | `launcher/.agents/skills/<skill>/SKILL.md` | Tauri/Rust: `tauri`, `tauri-security`, `tauri-ipc`; React: `react-vite`, `vercel-react-best-practices`; UI: `design-system`, `frontend-design`, `motion` |
| `fabric_mod/**` | `fabric_mod/.agents/skills/<skill>/SKILL.md` | Minecraft/Fabric: `fabric`, `minecraft-modding`; UI: `frontend-design`, `vercel-react-best-practices`; read only the relevant available skills |
| `luminants-design-kit/**` | Shared design specs + relevant skills in `launcher/.agents/skills/` | `design-system`, `brand`, `ui-styling`; preserve ecosystem-wide consistency |
| `temps/**`, `preview/**` | Relevant React/design/motion skills in `launcher/.agents/skills/` | Select only the skills actually relevant to the task |
| New area | Its own installed `.agents/skills/` if any; otherwise relevant existing catalogue | Choose skills by technology, verify file paths, and document new conventions |

**Routing rules:**

- Use the smallest relevant set (usually 1–3 skills), not every installed skill.
- For a multi-concern Go task, read `backend/.agents/skills/go-skills-router/SKILL.md` and then the **existing** recommended skills. That router may mention skills not installed here: skip absent files and do not invent them.
- When touching multiple areas, follow all applicable directory instructions; shared design rules apply across them.
- If no appropriate `SKILL.md` exists, proceed with repository conventions and checked official docs; **do not auto-download/install skills** without a request.
- Do not edit vendored skill libraries under `.agents/skills/` unless the task explicitly concerns them.

## 3. Source of truth and boundaries

- Brand/design: `luminants-design-kit/DESIGN.md` and canonical CSS tokens; launcher-specific layout: `luminants-design-kit/LAUNCHER.md`.
- Rating rules: `assets/Luminants_Rating_System.md`; change code and docs together if rules are intentionally revised.
- Ely.by launcher authentication: `launcher/src-tauri/src/auth.rs`, `launcher/README.md`; platform/game API contracts: `backend/api/openapi.yaml` and `backend/docs/`.
- `launcher/` is Tauri/Rust/React. `backend/` is Go/PostgreSQL/Redis. Do not mix their runtimes or turn a design prototype into an authoritative service.
- The Fabric client exists under `fabric_mod/`. Its source, bundled UI, and packaging rules are described by `fabric_mod/README.md` and `fabric_mod/scripts/package_launcher.sh`. Do not claim live Ely.by, MCEF, launcher-to-game or Purpur compatibility is proven without actually testing it. Inspect `server/` before describing the status of game-server integrations.
- Ely.by identity is **not** Minecraft license verification. Never describe WebSocket or a client mod list as proof of a trustworthy, unmodified game client.
- Never commit access tokens, passwords, `.env` files, account data, or private keys. Do not loosen existing auth/integrity rules as a shortcut to passing tests.

## 3a. Mandatory Minecraft/Java runtime provenance (Linux development host)

When implementing, debugging, packaging, or **live-testing Minecraft, Fabric, MCEF, authlib-injector, Java game startup, or a launcher-to-game integration**, use **only the Minecraft installation managed by Luminants Launcher** as the source of game/runtime files.

**Authoritative local installation root (on the development machine):**

```text
/home/arkfarin/.local/share/cc.luminants.launcher/game/
```

- Minecraft version files, libraries, assets, mods, and installation metadata must come from this Luminants-managed game directory and its verified launcher installation pipeline. The Minecraft `versions/` and `runtime/` directories are under this root.
- To **run Minecraft**, use the launcher's managed runtime when available: `/home/arkfarin/.local/share/cc.luminants.launcher/game/runtime/java25/bin/java`. For a real end-to-end check, launch Minecraft **through Luminants Launcher**, preserving its validated arguments, Ely.by session, `-javaagent`, and managed mod set. Do not substitute a hand-made vanilla/Gradle launch for this test.
- **Never use PrismLauncher** for any part of the workflow: do not read, probe, search for, copy from, symlink into, launch, or use Minecraft versions, instances, mods, libraries, assets, caches, or Java runtimes from PrismLauncher. Do not use another installed Minecraft client/profile as a fallback.
- When the managed game installation or Java runtime is missing, report the blocker and use the Luminants launcher's existing install/repair process. Do not silently fall back to PrismLauncher, `~/.minecraft`, system game caches, or a different profile.
- **Build-time exception:** the managed Java 25 runtime may be a JRE **without `javac`**. Compiling Fabric/Gradle Java sources may use a separately installed, verified **JDK 25 as a compiler/toolchain only**, but never as a replacement game installation or substitute for the Luminants-managed **runtime in live Minecraft tests**. Respect the repository's Gradle toolchain and packaging flow.
- Do not mutate or delete files in the managed installation manually, including hashes or pinned mods; use the launcher's verified repair/package/manifest workflow for changes.
- Before declaring a Java/Fabric fix validated, record which game directory, runtime executable, launcher build, embedded Fabric JAR and asset/video version were **actually used**. An isolated UI preview, Gradle unit test, or stale launcher binary is not evidence that the real launcher->Minecraft path works.
- This path is a **development-host convention**, not a path to hard-code into distributed client binaries. Other operating systems must use paths resolved by Luminants Launcher.

This policy applies in particular to `launcher/**`, `fabric_mod/**` and any new game/client integration code. It supplements scoped `AGENTS.md` files.

---

## 4. Creating new modules, screens, or Skills

- For a new UI screen: **reuse existing tokens and motion**, define real loading/error/empty/reconnect states, update `DESIGN.md` when introducing a shared component; add a separate surface-specific document only if it has meaningfully different layout needs.
- For a new backend module: keep it inside the modular monolith where possible; define interfaces/contracts, migrations, error handling, and tests alongside the implementation.
- For a new top-level project or a directory with materially different technology: add a scoped `AGENTS.md` linking back to this file, identify its sources of truth, relevant available Skills, and exact validation commands. Avoid boilerplate AGENTS files in every small package.
- If creating or importing a new Skill: use the local `<area>/.agents/skills/<name>/SKILL.md` convention, verify a real skill file exists and its instructions are safe, and document when to invoke it. Do not make up names or claim skills load automatically without reading them.
- When changing a shared token, synchronize `luminants-design-kit/src/styles/luminants.tokens.css` with `launcher/src/styles/luminants.tokens.css`; avoid second palettes in local CSS.

## 5. Verification and communication

- **Launcher:** from `launcher/`, run relevant `pnpm test`, `pnpm build`; for Rust changes use `cargo test --manifest-path src-tauri/Cargo.toml --locked` when available.
- **Fabric/UI:** from `fabric_mod/`, run relevant `pnpm --dir ui test`, `pnpm --dir ui build`, and Java/Gradle tests and packaging with a verified JDK 25 for compilation. To verify shipped changes, compare the bundled JAR, manifest hash/revision, rebuilt Launcher, and actual managed game installation.
- **Backend:** from `backend/`, run `go test ./...`, `go test -race ./...`, `go vet ./...` (integration tests need a separate development PostgreSQL/Redis).
- **Design/preview:** check changed token references, compare canonical and launcher CSS, and run `preview/test-browser.mjs` only if the browser prerequisites are present.
- Check `git diff --check`; report commands actually executed and any untested/blocked integration. Don't claim a real Ely.by login or Minecraft match was tested unless it was.
- Keep changes scoped to the request. Avoid unrelated dependency upgrades and destructive commands.
