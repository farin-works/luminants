#!/usr/bin/env python3
"""Regenerate local manifest cases from the exact real pins in mock/manifest.json.

The fixtures change configuration or testing conditions only. They never invent
Minecraft binaries, mod versions or artifact hashes.
"""
from __future__ import annotations

import copy
import json
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SOURCE = ROOT / "mock" / "manifest.json"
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

    missing = copy.deepcopy(source)
    missing["revision"] = "mock-missing-mod-test"
    missing["revisionNumber"] = source["revisionNumber"] + 2
    missing["mods"] = missing["mods"][:-1]
    save(directory, "missing-mod.json", missing)

    modified = copy.deepcopy(source)
    modified["revision"] = "mock-mod-integrity-test"
    modified["revisionNumber"] = source["revisionNumber"] + 3
    save(directory, "modified-mod.json", modified)

    schema = copy.deepcopy(source)
    schema["schemaVersion"] = 999
    save(directory, "incompatible-schema.json", schema)

    (directory / "invalid-manifest.json").write_bytes(b'{"schemaVersion":1,"mods": [broken json}\n')

    # Policy-negative fixtures. Do not invent compatible 26.1 pins.
    legacy = copy.deepcopy(source)
    legacy["minecraft"]["version"] = "26.1"
    save(directory, "unsupported-26.1.json", legacy)
    conflict = copy.deepcopy(update)
    conflict["revision"] += "-conflict"
    save(directory, "conflicting-update.json", conflict)
    corrupt = copy.deepcopy(update)
    corrupt["appearance"]["background"]["sha256"] = "0" * 64
    save(directory, "corrupted-background.json", corrupt)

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
