# Shared design kit agent instructions

Applies to `luminants-design-kit/**`; inherit [`../AGENTS.md`](../AGENTS.md).

- Read [`DESIGN.md`](DESIGN.md) first: it governs **all** Luminants UI. [`LAUNCHER.md`](LAUNCHER.md) governs launcher-specific placement, sizes and flows, **not** Minecraft UI, website layouts or admin screens. [INGAME.md](INGAME.md) governs the native game layout, HUD, focus and motion.
- For design work, use relevant *already installed* skills from `../launcher/.agents/skills/`: `design-system`, `brand`, `ui-styling`, and `motion` when applicable. Read each skill file before using it.
- The canonical CSS token file is `src/styles/luminants.tokens.css`. If it changes, synchronize `../launcher/src/styles/luminants.tokens.css` and check that the two copies still match.
- Keep game-only layout tokens separate. Use local Inter from src/fonts/ with its OFL license; do not introduce a CDN. Do not alter core brand colors unless the source logo/brand changes. Tier colors are semantic and sourced from `../assets/Luminants_Rating_System.md`. Do not use launcher window dimensions as global defaults.
- Reuse and preserve `../temps/src/LuminantsMotion.jsx` and companions for original motion choreography. Don't replace it with approximations without an explicit request.
- Document new shared tokens/components in `DESIGN.md`; keep surface-specific rules in a separate linked spec. Ensure states, accessibility, and reduced-motion guidance remain cross-platform.
- Verify links, CSS syntax, token synchronization and, when visual behavior changes, the relevant preview or real client.
