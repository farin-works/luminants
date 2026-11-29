#!/usr/bin/env python3
"""Read-only file acceptance gate for an EXISTING Minecraft installation.

Use the manifest bundled in this project's assets. This command is a
hash/allowlist oracle, NOT evidence that Minecraft launched or that an
account owns the game.
"""

import argparse
import hashlib
import json
from pathlib import Path, PurePosixPath
import stat
import sys
import zipfile

REQUIRED = frozenset(
    item["id"] for item in json.loads(
        (Path(__file__).resolve().parents[1] / "src/assets/manifest.json").read_text(encoding="utf-8")
    )["mods"]
)
BLOCKED_EXTENSIONS = (".jar", ".class", ".exe", ".dll", ".so", ".dylib")


def file_hash(path: Path, algorithm: str = "sha256") -> str:
    hasher = hashlib.new(algorithm)
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(256 * 1024), b""):
            hasher.update(chunk)
    return hasher.hexdigest()


def file_under_root(root: Path, relative: str) -> Path:
    if not relative or "\\" in relative or ":" in relative:
        raise ValueError("Unsafe game file path")
    pure = PurePosixPath(relative)
    if pure.is_absolute() or any(part in ("", ".", "..") for part in relative.split("/")):
        raise ValueError("Unsafe game file path")
    current = root
    for part in pure.parts:
        current = current / part
        if current.is_symlink():
            raise ValueError(f"Symlink in game path: {relative}")
    return current


def safe_zip_pack(path: Path) -> bool:
    with zipfile.ZipFile(path) as archive:
        if len(archive.infolist()) > 8192:
            raise ValueError("Resource pack has too many entries")
        total = 0
        names = set()
        for info in archive.infolist():
            relative = info.filename
            pure = PurePosixPath(relative)
            if not relative or "\\" in relative or pure.is_absolute() or any(
                part in ("", ".", "..") for part in relative.rstrip("/").split("/")
            ):
                raise ValueError("Unsafe resource pack entry")
            if relative.lower() in names:
                raise ValueError("Duplicate resource pack entry")
            names.add(relative.lower())
            if not info.is_dir() and relative.lower().endswith(BLOCKED_EXTENSIONS):
                raise ValueError("Resource pack contains executable code")
            mode = (info.external_attr >> 16) & 0o170000
            if mode and mode not in (stat.S_IFDIR, stat.S_IFREG):
                raise ValueError("Resource pack contains a special file")
            total += info.file_size
            if total > 2 * 1024**3:
                raise ValueError("Resource pack exceeds expansion cap")
        if "pack.mcmeta" not in names:
            raise ValueError("Resource pack has no pack.mcmeta")
        meta = archive.getinfo("pack.mcmeta")
        if meta.file_size > 65536:
            raise ValueError("Resource pack metadata exceeds size cap")
        payload = json.loads(archive.read(meta))
        if not isinstance(payload, dict) or not isinstance(payload.get("pack"), dict):
            raise ValueError("Invalid resource pack metadata")
    return True


def audit(game: Path, manifest: dict, previous_packs: dict | None = None) -> dict:
    findings: list[str] = []
    snapshots: dict[str, str] = {}
    if game.is_symlink() or not game.is_dir():
        raise ValueError("Game root must be an existing regular directory")
    mods = manifest.get("mods")
    if not isinstance(mods, list) or len(mods) != len(REQUIRED) or {m.get("id") for m in mods} != REQUIRED:
        raise ValueError("Manifest mod list does not match the bundled game configuration")
    packs = manifest.get("resourcePacks", {}).get("managed", [])
    if not isinstance(packs, list):
        raise ValueError("Invalid managed resource pack policy")
    expected = {}
    for item, kind in [(m, "mods") for m in mods] + [(p, "resourcepacks") for p in packs]:
        name = item.get("id")
        if not isinstance(name, str) or not name or any(c not in "abcdefghijklmnopqrstuvwxyz0123456789-_" for c in name):
            raise ValueError("Invalid managed file name")
        relative = f"{kind}/{name}.{'jar' if kind == 'mods' else 'zip'}"
        if relative in expected:
            raise ValueError("Duplicate managed file")
        expected[relative] = item
        file = file_under_root(game, relative)
        if not file.is_file():
            findings.append(f"MISSING {relative}")
            continue
        expected_hash, expected_size = item.get("sha512"), item.get("size")
        if not isinstance(expected_hash, str) or len(expected_hash) != 128 or not all(c in "0123456789abcdefABCDEF" for c in expected_hash):
            raise ValueError("Invalid manifest SHA-512")
        if type(expected_size) is not int or expected_size <= 0:
            raise ValueError("Invalid manifest artifact size")
        if file.stat().st_size != expected_size or file_hash(file, "sha512") != expected_hash.lower():
            findings.append(f"CORRUPT {relative}")

    mods_dir = file_under_root(game, "mods")
    if mods_dir.is_dir():
        for entry in mods_dir.iterdir():
            relative = f"mods/{entry.name}"
            if entry.is_symlink() or not entry.is_file():
                findings.append(f"UNSAFE-MOD-ENTRY {relative}")
            elif entry.suffix.lower() == ".jar" and relative not in expected:
                findings.append(f"UNKNOWN-JAR {relative}")

    user_packs_dir = file_under_root(game, "resourcepacks")
    if user_packs_dir.is_dir():
        for entry in user_packs_dir.iterdir():
            relative = f"resourcepacks/{entry.name}"
            if relative in expected:
                continue
            if entry.is_symlink() or not entry.is_file() or entry.suffix.lower() != ".zip":
                findings.append(f"UNSAFE-USER-PACK {relative}")
                continue
            try:
                safe_zip_pack(entry)
                snapshots[entry.name] = file_hash(entry)
            except (ValueError, OSError, json.JSONDecodeError, zipfile.BadZipFile, KeyError) as error:
                findings.append(f"BAD-USER-PACK {relative}: {type(error).__name__}")
    if previous_packs is not None:
        if not isinstance(previous_packs, dict) or any(not isinstance(k, str) or not isinstance(v, str) for k, v in previous_packs.items()):
            raise ValueError("Invalid previous user pack snapshot")
        for name, old in previous_packs.items():
            if snapshots.get(name) != old:
                findings.append(f"USER-PACK-CHANGED resourcepacks/{name}")
    return {
        "passed": not findings,
        "managedChecked": len(expected),
        "userPacks": snapshots,
        "findings": sorted(findings),
        "note": "File-only audit. Signed manifest, official E2E and Java startup require separate evidence.",
    }


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--game-dir", type=Path, required=True)
    parser.add_argument("--verified-manifest", type=Path, required=True)
    parser.add_argument("--before-user-packs", type=Path)
    parser.add_argument("--save-user-packs", type=Path)
    args = parser.parse_args()
    try:
        manifest = json.loads(args.verified_manifest.read_text(encoding="utf-8"))
        before = json.loads(args.before_user_packs.read_text(encoding="utf-8")) if args.before_user_packs else None
        result = audit(args.game_dir, manifest, before)
        print(json.dumps(result, ensure_ascii=False, indent=2))
        if args.save_user_packs:
            if not result["passed"]:
                raise ValueError("Refusing to store a snapshot of a failed installation")
            args.save_user_packs.write_text(json.dumps(result["userPacks"], sort_keys=True, indent=2) + "\n", encoding="utf-8")
        return 0 if result["passed"] else 1
    except (OSError, ValueError, TypeError, KeyError, json.JSONDecodeError, zipfile.BadZipFile) as error:
        print(f"Inspection failed: {error}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
