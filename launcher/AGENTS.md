# Launcher agent instructions (Tauri / Rust / React)

Applies to `launcher/**`. Read [`../AGENTS.md`](../AGENTS.md) and the launcher [`README.md`](README.md).

## Skills selection

Inspect `.agents/skills/` before each task and **read** relevant `SKILL.md` files:

- Rust/Tauri architecture and security: `tauri`, `tauri-security`, `tauri-framework-security`, `tauri-ipc`.
- Accounts, token storage, launch arguments: `tauri-security`, `tauri-framework-security`; use extra Tauri skills only when the specific API is involved.
- React components: `react-vite`, `vercel-react-best-practices`.
- Visual work: `design-system`, `frontend-design` (and `motion` for motion-specific tasks).
- Do not load the entire Tauri skill catalogue for every change.

## Product rules

- Follow [`../luminants-design-kit/DESIGN.md`](../luminants-design-kit/DESIGN.md) and the launcher-specific [`LAUNCHER.md`](../luminants-design-kit/LAUNCHER.md).
- Maintain the existing hero composition, controls and user flows. Keep current `launcher/src/styles/luminants.tokens.css` synchronized with the canonical design-kit CSS.
- The existing login provider is **Ely.by Yggdrasil**, not Microsoft OAuth. Never log or expose tokens through React IPC, process diagnostics or repository files.
- Preserve verified installation, authlib-injector hash checks and account boundaries. Luminants Backend is not necessary for launcher installation/login.
- Don't represent UI prototypes, simulated data, or unverified real Ely.by launches as completed production integrations.

## Checks

From `launcher/`: `pnpm test`, `pnpm build`; for native changes, `cargo test --manifest-path src-tauri/Cargo.toml --locked` and `cargo fmt --manifest-path src-tauri/Cargo.toml --check` when available. Browser-only previews do not replace real Tauri checks.
