# Offline configuration and installation fixtures

The authoritative production configuration is [`src/assets/manifest.json`](../../src/assets/manifest.json). These JSON files are **offline test inputs**, not selectable runtime manifests; no embedded game files or JARs are downloaded by the fixture generator.

From the launcher root, run `python3 scripts/generate_fixtures.py` followed by `python3 -m unittest discover -s tests -v`. The generator derives all cases from the bundled configuration and never alters it.

| Fixture | Purpose |
| --- | --- |
| `version-update.json` | A later revision with the same immutable pins, for comparison tests |
| `reduced-mod-set.json` | A new launcher release intentionally managing fewer mods; valid bundled configuration |
| `modified-mod.json` | Valid manifest used to test damaged local JAR detection |
| `incompatible-schema.json` | Unsupported schema version |
| `invalid-manifest.json` | Intentionally malformed JSON |
| `unsupported-java.json` | Java version rejected by the current Java 25 runtime policy |
| `unapproved-host.json` | Artifact URL points to a host absent from the bundled allowlist |
| `stale-26.1-plan.json` | Incomplete synthetic on-disk installation plan; never executable |

To test an installed game, use a disposable test directory. Do not manually replace `src/assets/manifest.json` in a packaged binary or use a fixture to bypass artifact verification. The actual launcher takes a newly bundled configuration only through an application rebuild and release.
