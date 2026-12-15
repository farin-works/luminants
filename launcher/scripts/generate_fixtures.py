#!/usr/bin/env python3
"""Regenerate local manifest cases from the exact real pins in src/assets/manifest.json.

The fixtures change configuration or testing conditions only. They never invent
Minecraft binaries, mod versions or artifact hashes.
"""
from __future__ import annotations

import copy
import json
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SOURCE = ROOT / "src" / "assets" / "manifest.json"
FIXTURES = ROOT / "mock" / "fixtures"


def save(directory: Path, name: str, data: dict) -> None:
    (directory / name).write_bytes((json.dumps(data, ensure_ascii=False, indent=2) + "\n").encode("utf-8"))


def generate(source_path: Path, directory: Path) -> None:
    directory.mkdir(parents=True, exist_ok=True)
    source = json.loads(source_path.read_text(encoding="utf-8"))

    update = copy.deepcopy(source)
    update["revision"] = f"{source['revision']}-update"
    update["revisionNumber"] = source["revisionNumber"] + 1
    save(directory, "version-update.json", update)

    reduced = copy.deepcopy(source)
    reduced["revision"] = "fixture-reduced-mod-set"
    reduced["revisionNumber"] = source["revisionNumber"] + 2
    # Remove the last remote mod, not the required embedded client.
    remote_index = next(i for i in reversed(range(len(reduced["mods"])))
                        if reduced["mods"][i]["id"] != "luminants")
    reduced["mods"].pop(remote_index)
    save(directory, "reduced-mod-set.json", reduced)

    modified = copy.deepcopy(source)
    modified["revision"] = "mock-mod-integrity-test"
    modified["revisionNumber"] = source["revisionNumber"] + 3
    save(directory, "modified-mod.json", modified)

    schema = copy.deepcopy(source)
    schema["schemaVersion"] = 999
    save(directory, "incompatible-schema.json", schema)

    (directory / "invalid-manifest.json").write_bytes(b'{"schemaVersion":1,"mods": [broken json}\n')

    # The current runtime provisions Java 25. A wrong Java target must fail.
    unsupported = copy.deepcopy(source)
    unsupported["minecraft"]["javaMajor"] = 21
    save(directory, "unsupported-java.json", unsupported)
    corrupt = copy.deepcopy(update)
    corrupt["mods"][0]["url"] = "https://untrusted.example/malicious.jar"
    save(directory, "unapproved-host.json", corrupt)

    # Synthetic stale local plan, deliberately incomplete and never executable.
    # Copy only into a disposable game's installation.json for startup checks.
    save(directory, "stale-26.1-plan.json", {
        "revision": "synthetic-26.1", "artifacts": [], "classpath": [],
        "main_class": "", "jvm": [], "game": [], "asset_index": "", "java": None,
    })


def main() -> None:
    generate(SOURCE, FIXTURES)
    print("Generated mock scenarios; negative fixtures are intentionally invalid")


if __name__ == "__main__":
    main()
