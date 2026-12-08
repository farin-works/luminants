#!/usr/bin/env python3
"""Wrap pinned FFmpeg artifacts as deterministic Fabric nested mods.

No FFmpeg code, native library, executable or Maven coordinate is changed.
The sole addition is a valid fabric.mod.json containing a SemVer-compatible
mod version. Loom then recognizes each archive as a mod and embeds it as-is,
instead of synthesizing invalid metadata from the Maven version.
"""

from __future__ import annotations

import json
from pathlib import Path
import sys
from zipfile import ZipFile, ZipInfo, ZIP_DEFLATED

UPSTREAM = "7.1-1.5.11"
FABRIC_VERSION = "7.1.0+bytedeco.1.5.11"
SPECS = (
    ("", "org_bytedeco_ffmpeg"),
    ("-linux-x86_64", "org_bytedeco_ffmpeg_linux-x86_64"),
    ("-windows-x86_64", "org_bytedeco_ffmpeg_windows-x86_64"),
)


def wrap(input_path: Path, target: Path, suffix: str, mod_id: str) -> None:
    with ZipFile(input_path) as source:
        names = set(source.namelist())
        if "fabric.mod.json" in names:
            raise ValueError(f"upstream FFmpeg unexpectedly already contains Fabric metadata: {input_path}")
        if not any(entry.startswith("org/bytedeco/ffmpeg/") for entry in names):
            raise ValueError(f"not an FFmpeg JavaCPP preset: {input_path}")
        if not suffix and not any(name.endswith("/avcodec.class") for name in names):
            raise ValueError("FFmpeg base artifact is missing Java classes")
        if suffix and not any(name.startswith(f"org/bytedeco/ffmpeg/{suffix[1:]}/") for name in names):
            raise ValueError(f"missing native platform directory for {suffix}")

        target.parent.mkdir(parents=True, exist_ok=True)
        metadata = {
            "schemaVersion": 1,
            "id": mod_id,
            "version": FABRIC_VERSION,
            "name": f"FFmpeg JavaCPP preset {UPSTREAM}{suffix}",
            "environment": "client",
            "custom": {
                "luminants:originalMavenCoordinate": f"org.bytedeco:ffmpeg:{UPSTREAM}{(':' + suffix[1:]) if suffix else ''}",
                "luminants:normalizedForFabricLoader": True,
            },
        }
        entries = [(name, source.read(name), source.getinfo(name)) for name in names if not name.endswith("/")]
        entries.append(("fabric.mod.json", (json.dumps(metadata, separators=(",", ":"), sort_keys=True) + "\n").encode(), None))

        # Fixed timestamps, ordering and compression make the resulting mod
        # independent of the workstation, cache and ZIP entry creation time.
        with ZipFile(target, "w", compression=ZIP_DEFLATED, compresslevel=6) as wrapped:
            for name, data, original in sorted(entries, key=lambda x: x[0]):
                info = ZipInfo(name, date_time=(1980, 1, 1, 0, 0, 0))
                info.compress_type = ZIP_DEFLATED
                info.create_system = original.create_system if original else 3
                info.external_attr = original.external_attr if original else (0o644 << 16)
                wrapped.writestr(info, data, compress_type=ZIP_DEFLATED, compresslevel=6)


def main() -> None:
    if len(sys.argv) != 5:
        raise SystemExit("usage: normalize_ffmpeg_jij.py output-directory base.jar linux.jar windows.jar")
    directory = Path(sys.argv[1])
    for (suffix, mod_id), input_file in zip(SPECS, map(Path, sys.argv[2:]), strict=True):
        name = f"ffmpeg-{FABRIC_VERSION}{suffix}.jar"
        wrap(input_file, directory / name, suffix, mod_id)
        print("Normalized nested FFmpeg:", name, FABRIC_VERSION)


if __name__ == "__main__":
    main()
