#!/usr/bin/env python3
"""Verify manifest pins against authoritative metadata without downloading game artifacts.

Reads only Mojang version JSON, Fabric loader profile JSON, and Modrinth API
JSON. Does not retrieve or install Minecraft, a Java runtime, or mod binaries.
"""

import hashlib
import json
import zipfile
import pathlib
import sys
import urllib.request

ROOT = pathlib.Path(__file__).resolve().parent.parent
MANIFEST = json.loads((ROOT / "src/assets/manifest.json").read_text())
AUDIT = json.loads((ROOT / "mock/pins-audit.json").read_text())
HEADERS = {"User-Agent": "LuminantsLauncher-metadata-check/0.1"}


def get_json(url: str):
    if not url.startswith("https://"):
        raise RuntimeError(f"Metadata source is not HTTPS: {url}")
    request = urllib.request.Request(url, headers=HEADERS)
    with urllib.request.urlopen(request, timeout=25) as response:
        if response.url != url:
            raise RuntimeError("Metadata URL redirected unexpectedly")
        raw = response.read(4_000_001)
        if len(raw) > 4_000_000:
            raise RuntimeError("Metadata response exceeded limit")
    return json.loads(raw)


def verify_bundled(manifest: dict, path: pathlib.Path) -> None:
    mods = manifest["mods"]
    matches = [m for m in mods if m["id"] == "luminants"]
    if len(matches) != 1 or matches[0]["url"] != "bundled:luminants" or manifest["revisionNumber"] < 1000:
        raise RuntimeError("Missing or invalid Luminants bundle")
    if any(m["url"].lower().startswith("bundled:") for m in mods if m["id"] != "luminants") or any(
        m["url"].lower().startswith("bundled:") for m in manifest["resourcePacks"]["managed"]
    ):
        raise RuntimeError("Bundled URL used outside Luminants mod")
    pin = matches[0]
    data = path.read_bytes()
    if len(data) != pin["size"] or hashlib.sha512(data).hexdigest() != pin["sha512"]:
        raise RuntimeError("Embedded Luminants JAR pin mismatch")
    with zipfile.ZipFile(path) as jar:
        metadata = json.loads(jar.read("fabric.mod.json"))
        if jar.testzip() or metadata["id"] != "luminants" or metadata["version"] != pin["version"]:
            raise RuntimeError("Embedded Luminants JAR metadata mismatch")
    print(f"Verified embedded Luminants JAR: {pin['size']} bytes")


def check():
    verify_bundled(MANIFEST, ROOT / "src-tauri/resources/luminants-fabric.jar")
    game = MANIFEST["minecraft"]
    release_list = get_json("https://piston-meta.mojang.com/mc/game/version_manifest_v2.json")
    selected = next((entry for entry in release_list["versions"] if entry["id"] == game["version"]
                     and entry["type"] == "release"), None)
    if not selected:
        raise RuntimeError(f"Official Minecraft release {game['version']} unavailable")
    release = get_json(selected["url"])
    if release["id"] != game["version"] or release["javaVersion"]["majorVersion"] != game["javaMajor"]:
        raise RuntimeError("Official Minecraft version or Java runtime requirements mismatched")
    loader = get_json("https://meta.fabricmc.net/v2/versions/loader/")
    if not any(item["version"] == game["loaderVersion"] and item["stable"] for item in loader):
        raise RuntimeError("Pinned Fabric Loader version does not exist as a stable release")
    profile_url = f"https://meta.fabricmc.net/v2/versions/loader/{game['version']}/{game['loaderVersion']}/profile/json"
    profile = get_json(profile_url)
    if profile["inheritsFrom"] != game["version"]:
        raise RuntimeError("Fabric profile inherits the wrong Minecraft version")

    pinned = {record["id"]: record for record in MANIFEST["mods"] if record["id"] != "luminants"}
    ids = {entry["id"]: entry["modrinthVersionId"] for entry in AUDIT}
    by_project = {entry["projectId"]: entry["id"] for entry in AUDIT}
    if set(ids) != set(pinned) or not pinned:
        raise RuntimeError("Pin audit is incomplete")
    for entry in AUDIT:
        info = get_json(f"https://api.modrinth.com/v2/version/{entry['modrinthVersionId']}")
        record = pinned[entry["id"]]
        if (info["id"] != entry["modrinthVersionId"]
                or info["version_number"] != record["version"]
                or info["version_type"] != "release"
                or game["version"] not in info["game_versions"]
                or "fabric" not in info["loaders"]):
            raise RuntimeError(f"Mod compatibility metadata changed: {entry['id']}")
        if not any(file["url"] == record["url"]
                   and file["size"] == record["size"]
                   and file["hashes"].get("sha512") == record["sha512"]
                   for file in info["files"]):
            raise RuntimeError(f"Mod file URL/hash/size mismatch: {entry['id']}")
        for dependency in info.get("dependencies", []):
            if dependency.get("dependency_type") != "required":
                continue
            required_id = dependency.get("project_id")
            if required_id and required_id not in by_project:
                raise RuntimeError(f"Undeclared required mod dependency: {entry['id']}")
            required_version = dependency.get("version_id")
            if required_version and required_version not in ids.values():
                raise RuntimeError(f"Incorrect required mod version: {entry['id']}")
        print(f"Verified metadata: {entry['id']} {record['version']} ({record['size']} bytes)")
    print(f"Verified official metadata: Minecraft {game['version']} / Java {game['javaMajor']} / Fabric {game['loaderVersion']}")
    print("No executable artifacts downloaded")


if __name__ == "__main__":
    try:
        check()
    except (OSError, KeyError, ValueError, RuntimeError) as error:
        print(f"Metadata validation failed: {error}", file=sys.stderr)
        sys.exit(1)
