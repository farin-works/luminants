#!/usr/bin/env python3
"""Publish the bundled home background into the local mock manifest.

Changes to the mock manifest get a new revision, preserving the launcher's
rollback protection. No network access or game downloads are required.
"""

from __future__ import annotations

import hashlib
import json
import re
from pathlib import Path

from generate_fixtures import generate


ROOT = Path(__file__).resolve().parent.parent


def main() -> None:
    source = ROOT / "src" / "assets" / "bg.webp"
    target = ROOT / "mock" / "assets" / "bg.webp"
    manifest_path = ROOT / "mock" / "manifest.json"
    content = source.read_bytes()
    if len(content) < 12 or content[:4] != b"RIFF" or content[8:12] != b"WEBP":
        raise SystemExit("src/assets/bg.webp is not a WebP file")
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    digest = hashlib.sha256(content).hexdigest()
    if target.is_file() and target.read_bytes() == content and manifest["appearance"]["background"]["sha256"] == digest:
        print("Mock background is already up to date")
        return
    previous_revision = manifest["revision"]
    sequence = manifest["revisionNumber"]
    if not isinstance(sequence, int) or isinstance(sequence, bool) or sequence < 1:
        raise SystemExit("Invalid current mock revisionNumber")
    revision_parts = re.fullmatch(r"(.+?)-(\d+)", previous_revision)
    manifest["revisionNumber"] = sequence + 1
    manifest["revision"] = (
        f"{revision_parts.group(1)}-{int(revision_parts.group(2)) + 1:0{len(revision_parts.group(2))}d}"
        if revision_parts else f"{previous_revision}-background-{sequence + 1}"
    )
    manifest["appearance"]["background"]["sha256"] = digest
    target.write_bytes(content)
    manifest_path.write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    generate(manifest_path, ROOT / "mock" / "fixtures")
    print(f"Updated mock background and manifest to revision {manifest['revisionNumber']}")
    print("Restart the local mock server to serve the new background")


if __name__ == "__main__":
    main()
