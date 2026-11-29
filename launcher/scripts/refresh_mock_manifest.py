#!/usr/bin/env python3
"""Pin genuine, game-version-specific Modrinth metadata, without downloading game files.

This utility is deliberately explicit. It is not run by the launcher at startup:
real installations consume immutable URLs, hashes and sizes from LUMINANTS_DATA.
"""

from __future__ import annotations

import hashlib
import json
import pathlib
import urllib.parse
import urllib.request

ROOT = pathlib.Path(__file__).resolve().parent.parent
GAME = "26.2"
LOADER = "fabric"
MODS = {
    "fabric-api": "P7dR8mSH",
    "sodium": "AANobbMI",
    "iris": "YL57xq9U",
    "entity-culling": "NNAgCjsB",
    "ferritecore": "uXXizFIs",
    "lithium": "gvQqBUqZ",
    "immediatelyfast": "5ZwdcRci",
}


def fetch(url: str):
    request = urllib.request.Request(url, headers={"User-Agent": "LuminantsLauncher-dev/0.1 (metadata pinning)"})
    with urllib.request.urlopen(request, timeout=20) as reply:
        return json.load(reply)


def main() -> None:
    manifest_mods = []
    audit = []
    for name, project in MODS.items():
        params = urllib.parse.urlencode({
            "game_versions": json.dumps([GAME]),
            "loaders": json.dumps([LOADER]),
        })
        versions = fetch(f"https://api.modrinth.com/v2/project/{project}/version?{params}")
        candidates = [v for v in versions if GAME in v.get("game_versions", [])
                      and LOADER in v.get("loaders", []) and v.get("version_type") == "release"]
        candidates.sort(key=lambda v: v["date_published"], reverse=True)
        if not candidates:
            raise RuntimeError(f"{name}: no stable, Fabric-compatible {GAME} release on Modrinth")
        release = candidates[0]
        files = [f for f in release["files"] if f["filename"].lower().endswith(".jar")
                 and f.get("hashes", {}).get("sha512") and f.get("size")]
        files.sort(key=lambda f: not f.get("primary", False))
        if not files:
            raise RuntimeError(f"{name}: no JAR with SHA512 and size")
        file = files[0]
        if not file["url"].startswith("https://"):
            raise RuntimeError(f"{name}: non-HTTPS artifact URL")
        manifest_mods.append({
            "id": name,
            "version": release["version_number"],
            "url": file["url"],
            "sha512": file["hashes"]["sha512"].lower(),
            "size": file["size"],
        })
        audit.append({
            "id": name,
            "projectId": project,
            "modrinthVersionId": release["id"],
            "published": release["date_published"],
            "fileName": file["filename"],
            "dependencies": release.get("dependencies", []),
        })

    background_path = ROOT / "mock" / "assets" / "bg.webp"
    if not background_path.exists():
        raise RuntimeError("Copy assets/bg.webp into mock/assets/bg.webp first")
    background_hash = hashlib.sha256(background_path.read_bytes()).hexdigest()
    manifest = {
        "schemaVersion": 1,
        "revision": "mock-26.2-001",
        "revisionNumber": 1,
        "channel": "stable",
        "minLauncherVersion": "0.1.0",
        "minecraft": {"version": GAME, "loader": LOADER, "loaderVersion": "0.20.1", "javaMajor": 25},
        "mods": manifest_mods,
        "resourcePacks": {"managed": [], "allowUserPacks": True},
        "appearance": {"background": {"url": "http://127.0.0.1:8765/assets/bg.webp", "sha256": background_hash}},
        "security": {"unknownMods": "quarantine"},
    }
    (ROOT / "mock" / "manifest.json").write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + "\n")
    (ROOT / "mock" / "pins-audit.json").write_text(json.dumps(audit, ensure_ascii=False, indent=2) + "\n")
    print(f"Pinned {len(manifest_mods)} real metadata records for {GAME} ({LOADER}); no game or mod JARs downloaded")
    for mod in manifest_mods:
        print(f"  {mod['id']}: {mod['version']} ({mod['size']} bytes)")


if __name__ == "__main__":
    main()
