# Luminants localhost fixture scenarios

The main `../manifest.json` contains real, pinned Modrinth metadata for Fabric on Minecraft Java 26.2. No Minecraft binaries or mod JARs are redistributed or fabricated here.

Select an alternate manifest with `LUMINANTS_MOCK_FIXTURE=fixtures/<filename>` before invoking `scripts/mock_data.sh` (PowerShell: `$env:LUMINANTS_MOCK_FIXTURE = 'fixtures/<filename>'` before `scripts/mock_data.ps1`). Both wrappers use the same Python supervisor, which binds the loopback socket before starting Tauri and generates scenario files in an isolated temporary tree. For HTTP-only verification, use `python3 scripts/prepare_mock.py 8766 --serve-only --fixture fixtures/version-update.json` (Windows: `python`). No launcher is started in this mode.

Regenerate fixtures with `python3 scripts/generate_fixtures.py` and validate them with `python3 -m unittest discover -s tests -v` from the launcher root. To check remote metadata only, run `python3 scripts/verify_remote_pins.py`. On Windows use `python` instead of `python3`. None of these commands downloads game binaries.

| Fixture | Expected effect |
| --- | --- |
| `version-update.json` | Revision `mock-26.2-002`, `revisionNumber` one greater than the base: exercises reconciliation with the same genuine pins. It is not a complete 26.1-to-26.2 migration fixture. |
| `missing-mod.json` | Omits ImmediatelyFast from the seven required entries. Strict validation must reject this policy violation. To test **repair** of a missing installed mod, use `manifest.json` and remove a test instance's mod JAR. |
| `modified-mod.json` | Keeps original real hashes. Corrupt an installed test instance's mod JAR and verify that the launcher detects and repairs it. No fake hash is inserted. |
| `incompatible-schema.json` | Schema version 999 must fail before file installation. |
| `invalid-manifest.json` | Intentionally malformed JSON must fail parsing. |
| `unsupported-26.1.json` | Negative policy test: current launcher supports only 26.2. The mod pins deliberately remain the original 26.2 pins; this is not a valid 26.1 release. |
| `conflicting-update.json` | Same revision number as `version-update.json`, different bytes. Accept the update first, then reject the conflict with the same isolated trust history. |
| `corrupted-background.json` | Valid JSON but intentionally wrong background digest; initialization must fail. |
| `stale-26.1-plan.json` | Synthetic incomplete local installation plan. Copy to `installation.json` in a disposable game directory and initialize with the base 26.2 manifest; it must not become READY. This is not an executable or complete legacy install. |

For a missing managed resource pack test, publish a **real, hash-pinned pack** in an isolated mock manifest and remove only that pack in the test game directory. The main fixture intentionally specifies no managed packs.

Disconnect localhost or stop the server to test transient network errors. Production manifests require HTTPS and a trusted signature; all localhost unsigned fixtures are for debug builds only.

Use isolated launcher configuration/data directories or a disposable OS test user for independent scenarios. The native revision floor applies to debug fixtures too: returning to an earlier fixture after accepting a higher `revisionNumber`, or changing bytes at the same revision (including changing the mock port), is rejected. Do not remove production trust history to run fixture tests. Actual repair/install/launch clicks retrieve game artifacts; metadata and unit checks do not require them.

The supervisor regenerates all additional fixtures in the temporary server root; to inspect them on disk explicitly, run the generator. Stop HTTP-only mode with Ctrl+C. Forced process termination can leave a disposable temporary folder behind. The wrappers do not isolate the launcher's OS credential vault or game directory; use a separate test OS user for native GUI checks.
