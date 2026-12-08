#!/usr/bin/env python3
"""Fail closed if the packaged Minecraft font differs from the current sources.

This verifies distribution bytes and Minecraft resource paths. Minecraft's actual
FontManager/FreeType reload still needs an explicitly permitted live game test.
"""

import argparse
import hashlib
import json
from pathlib import Path
import sys
from zipfile import BadZipFile, ZipFile


FONT_DEFINITION = "assets/luminants/font/ui.json"
INTER_FILE = "assets/luminants/font/inter.ttf"
FONT_LICENSE = "assets/luminants/font/OFL.txt"
FONT_RESOURCES = (FONT_DEFINITION, INTER_FILE, FONT_LICENSE)


def verify_font_definition(data: bytes) -> None:
    try:
        definition = json.loads(data.decode("utf-8"))
    except (UnicodeError, ValueError) as error:
        raise ValueError(f"Minecraft font JSON is invalid: {error}") from error
    providers = definition.get("providers") if isinstance(definition, dict) else None
    if not isinstance(providers, list) or len(providers) != 2:
        raise ValueError("Font definition must contain Inter followed by vanilla fallback")
    inter, fallback = providers
    if not isinstance(inter, dict) or inter.get("type") != "ttf":
        raise ValueError("First font provider must be Minecraft's TTF provider")
    if inter.get("file") != "luminants:inter.ttf":
        raise ValueError("TTF location must resolve under assets/luminants/font/inter.ttf")
    if not isinstance(fallback, dict) or fallback != {
        "type": "reference", "id": "minecraft:default"
    }:
        raise ValueError("Minecraft default font fallback must follow Inter")


def verify_jar(jar_path: Path, source_root: Path) -> tuple[int, str]:
    if not jar_path.is_file():
        raise ValueError(f"Missing JAR: {jar_path}")
    expected = {}
    for name in FONT_RESOURCES:
        source = source_root / name
        if not source.is_file():
            raise ValueError(f"Missing source font resource: {source}")
        expected[name] = source.read_bytes()
        if not expected[name]:
            raise ValueError(f"Empty source font resource: {source}")
    verify_font_definition(expected[FONT_DEFINITION])
    if expected[INTER_FILE][:4] not in (b"\x00\x01\x00\x00", b"OTTO", b"true"):
        raise ValueError("Bundled Inter file has an invalid TrueType/OpenType signature")

    try:
        with ZipFile(jar_path) as packaged:
            names = packaged.namelist()
            for name, source_bytes in expected.items():
                if names.count(name) != 1:
                    raise ValueError(f"Expected exactly one {name} in {jar_path}")
                if packaged.read(name) != source_bytes:
                    raise ValueError(f"Stale or corrupted font resource in {jar_path}: {name}")
    except BadZipFile as error:
        raise ValueError(f"Invalid JAR archive {jar_path}: {error}") from error

    data = jar_path.read_bytes()
    return len(data), hashlib.sha512(data).hexdigest()


def verify_bundle(
    jar_path: Path, source_root: Path, embedded: Path | None = None,
    manifest_path: Path | None = None,
) -> tuple[int, str]:
    size, digest = verify_jar(jar_path, source_root)
    if embedded is not None:
        embedded_size, embedded_digest = verify_jar(embedded, source_root)
        if (size, digest) != (embedded_size, embedded_digest):
            raise ValueError("Production JAR and Launcher embedded JAR differ")
    if manifest_path is not None:
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
        pins = [mod for mod in manifest.get("mods", []) if mod.get("id") == "luminants"]
        if len(pins) != 1 or pins[0].get("url") != "bundled:luminants":
            raise ValueError("Manifest must have exactly one bundled:luminants pin")
        if pins[0].get("sha512") != digest or pins[0].get("size") != size:
            raise ValueError("Manifest SHA-512 or size does not match both JARs")
        revision_number = manifest.get("revisionNumber")
        minecraft = manifest.get("minecraft")
        if (type(revision_number) is not int or revision_number < 1 or
                not isinstance(minecraft, dict) or
                manifest.get("revision") !=
                f"luminants-{minecraft.get('version')}-{revision_number:03d}"):
            raise ValueError("Manifest revision is inconsistent with revisionNumber")
    return size, digest


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, required=True)
    parser.add_argument("--source", type=Path, required=True)
    parser.add_argument("--embedded", type=Path)
    parser.add_argument("--manifest", type=Path)
    args = parser.parse_args()
    try:
        size, digest = verify_bundle(args.jar, args.source, args.embedded, args.manifest)
    except (OSError, ValueError, KeyError) as error:
        print(f"Font bundle validation FAILED: {error}", file=sys.stderr)
        return 1
    print(f"Font bundle validation OK: {args.jar} ({size} bytes, SHA-512 {digest})")
    if args.embedded:
        print(f"Verified identical Launcher embedded JAR: {args.embedded}")
    if args.manifest:
        print(f"Verified manifest: {args.manifest}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
