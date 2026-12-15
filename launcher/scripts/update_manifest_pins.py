#!/usr/bin/env python3
"""Pin genuine, game-version-specific Modrinth metadata, without downloading game files.

This utility is deliberately explicit. It updates the bundled manifest used at build time;
release a new launcher to distribute the updated artifact pins.
"""

from __future__ import annotations

import json
import pathlib
import urllib.parse
import urllib.request

from verify_remote_pins import verify_bundled

ROOT = pathlib.Path(__file__).resolve().parent.parent
SOURCE = ROOT / "src/assets/manifest.json"
AUDIT = ROOT / "mock/pins-audit.json"


def fetch(url: str):
    request = urllib.request.Request(url, headers={"User-Agent": "LuminantsLauncher-dev/0.1 (metadata pinning)"})
    with urllib.request.urlopen(request, timeout=20) as reply:
        return json.load(reply)


def main() -> None:
    manifest = json.loads(SOURCE.read_text(encoding="utf-8"))
    verify_bundled(manifest, ROOT / "src-tauri/resources/luminants-fabric.jar")
    previous = json.loads(AUDIT.read_text(encoding="utf-8"))
    projects = {item["id"]: item["projectId"] for item in previous}
    if set(projects) != {item["id"] for item in manifest["mods"] if item["id"] != "luminants"}:
        raise RuntimeError("Update mock/pins-audit.json project IDs to match bundled mods first")
    game = manifest["minecraft"]["version"]
    loader = manifest["minecraft"]["loader"]
    manifest_mods = []
    audit = []
    for name, project in projects.items():
        params = urllib.parse.urlencode({
            "game_versions": json.dumps([game]),
            "loaders": json.dumps([loader]),
        })
        versions = fetch(f"https://api.modrinth.com/v2/project/{project}/version?{params}")
        candidates = [v for v in versions if game in v.get("game_versions", [])
                      and loader in v.get("loaders", []) and v.get("version_type") == "release"]
        candidates.sort(key=lambda v: v["date_published"], reverse=True)
        if not candidates:
            raise RuntimeError(f"{name}: no stable, Fabric-compatible {game} release on Modrinth")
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

    # Keep the local artifact unchanged and preserve the original manifest order.
    updated = {mod["id"]: mod for mod in manifest_mods}
    manifest_mods = [updated.get(mod["id"], mod) for mod in manifest["mods"]]
    if manifest["mods"] != manifest_mods:
        manifest["mods"] = manifest_mods
        manifest["revisionNumber"] += 1
        manifest["revision"] = f"luminants-{game}-{manifest['revisionNumber']:03d}"
        SOURCE.write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        print("Bundled manifest updated; rebuild and distribute a new launcher")
    else:
        print("Bundled mod pins are unchanged")
    AUDIT.write_text(json.dumps(audit, ensure_ascii=False, indent=2) + "\n")
    print(f"Pinned {len(manifest_mods)} real metadata records for {game} ({loader}); no game or mod JARs downloaded")
    for mod in manifest_mods:
        print(f"  {mod['id']}: {mod['version']} ({mod['size']} bytes)")


if __name__ == "__main__":
    main()
