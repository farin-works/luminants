#!/usr/bin/env python3
"""Update only the packaged browser UI in an already compiled Fabric JAR.

This is for environments where the Luminants-managed Java runtime is a JRE
without javac. A Java/Fabric source change MUST use a real JDK 25 build instead.
No Minecraft process or Java installation outside Luminants Launcher is used.
"""

from __future__ import annotations

import hashlib
import json
import os
from pathlib import Path
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[1]
REPO = ROOT.parent
WEB_ROOT = 'assets/luminants/web/'
MANIFEST = REPO / 'launcher/src/assets/manifest.json'
OUTPUT = REPO / 'launcher/src-tauri/resources/luminants-fabric.jar'
MEDIA = (
    REPO / 'assets/Luminants_logo.svg',
    REPO / 'assets/lobby_bg.m4a',
    REPO / 'assets/lobby_bg.mp4',
    REPO / 'assets/lobby_bg.webm',
    REPO / 'assets/lobby_bg_poster.jpg',
)


def main() -> None:
    version = next(
        line.split('=', 1)[1].strip()
        for line in (ROOT / 'gradle.properties').read_text().splitlines()
        if line.startswith('mod_version=')
    )
    compiled = ROOT / f'build/libs/luminants-fabric-{version}.jar'
    dist = ROOT / 'ui/dist'
    if not zipfile.is_zipfile(compiled):
        raise SystemExit('A compiled Luminants Fabric JAR is required first')
    if not (dist / 'index.html').is_file():
        raise SystemExit('Run pnpm --dir fabric_mod/ui build first')
    if any(p.stat().st_mtime > compiled.stat().st_mtime for p in (ROOT / 'src/main/java').rglob('*.java')):
        raise SystemExit('Java sources are newer than the compiled JAR: build with a JDK 25 before repacking UI')
    payload = {WEB_ROOT + p.relative_to(dist).as_posix(): p for p in dist.rglob('*') if p.is_file()}
    payload.update({WEB_ROOT + 'media/' + p.name: p for p in MEDIA})
    if any(not p.is_file() for p in payload.values()):
        raise SystemExit('Missing required Luminants lobby media')

    with zipfile.ZipFile(compiled) as source:
        existing = set(source.namelist())
        if 'fabric.mod.json' not in existing or not any(p.endswith('LuminantsClient.class') for p in existing):
            raise SystemExit('Refusing to modify an unexpected Fabric archive')
        with tempfile.NamedTemporaryFile(prefix='luminants-fabric-', suffix='.jar', dir=OUTPUT.parent, delete=False) as temp:
            staged = Path(temp.name)
        try:
            with zipfile.ZipFile(staged, 'w') as target:
                for info in source.infolist():
                    if info.filename.startswith(WEB_ROOT):
                        continue
                    target.writestr(info, source.read(info.filename))
                for name, path in sorted(payload.items()):
                    info = zipfile.ZipInfo(name, (1980, 2, 1, 0, 0, 0))
                    info.compress_type = zipfile.ZIP_STORED if name.endswith(('.mp4', '.webm', '.m4a', '.jpg')) else zipfile.ZIP_DEFLATED
                    with target.open(info, 'w', force_zip64=True) as stream, path.open('rb') as original:
                        while chunk := original.read(1024 * 1024):
                            stream.write(chunk)
            with zipfile.ZipFile(staged) as result:
                names = set(result.namelist())
                assert WEB_ROOT + 'media/lobby_bg.mp4' in names
                assert WEB_ROOT + 'media/lobby_bg.webm' in names
                assert WEB_ROOT + 'media/lobby_bg_poster.jpg' in names
                assert WEB_ROOT + 'index.html' in names
                if any('hall-of-challengers' in p for p in names):
                    raise SystemExit('Legacy Hall of Challengers still exists in production UI — remove before packaging')

            digest = hashlib.sha512(staged.read_bytes()).hexdigest()
            manifest = json.loads(MANIFEST.read_text(encoding='utf-8'))
            mods = [m for m in manifest['mods'] if m['id'] == 'luminants']
            if len(mods) != 1 or mods[0]['url'] != 'bundled:luminants':
                raise SystemExit('Launcher manifest is missing its bundled Luminants mod')
            mod = mods[0]
            if mod['sha512'] != digest:
                manifest['revisionNumber'] += 1
                manifest['revision'] = f"luminants-{manifest['minecraft']['version']}-{manifest['revisionNumber']:03}"
            mod['sha512'] = digest
            mod['size'] = staged.stat().st_size
            os.replace(staged, OUTPUT)
            MANIFEST.write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
            print(f'Bundled updated UI in {OUTPUT}, size {mod["size"]}, revision {manifest["revision"]}, SHA-512 {digest}')
            print('NOTE: Java classes were preserved; rebuild the Launcher and repair installed Minecraft to distribute this JAR.')
        finally:
            staged.unlink(missing_ok=True)


if __name__ == '__main__':
    main()
