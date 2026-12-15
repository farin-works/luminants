#!/usr/bin/env bash
set -euo pipefail
cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.."
./gradlew assemble -x test
python3 - <<'PY'
import hashlib
import io
import json
import os
import pathlib
import tempfile
import zipfile

fabric = pathlib.Path.cwd()
launcher = fabric.parent / "launcher"
jars = list((fabric / "build/libs").glob("luminants-fabric-*.jar"))
jars = [p for p in jars if not p.name.endswith(("-sources.jar", "-dev.jar", "-javadoc.jar"))]
if len(jars) != 1:
    raise SystemExit(f"Expected exactly one production Luminants JAR, found {jars}")
data = jars[0].read_bytes()
with zipfile.ZipFile(io.BytesIO(data)) as jar:
    if jar.testzip() or len(jar.namelist()) != len(set(jar.namelist())):
        raise SystemExit("Invalid or duplicate JAR entries")
    metadata = json.loads(jar.read("fabric.mod.json"))
    if metadata["id"] != "luminants" or metadata["environment"] != "client":
        raise SystemExit("Unexpected mod metadata")
    entrypoints = metadata["entrypoints"]["client"]
    if entrypoints != ["org.luminants.client.LuminantsClient"]:
        raise SystemExit("Unexpected client entrypoint")
    for entrypoint in entrypoints:
        if entrypoint.replace(".", "/") + ".class" not in jar.namelist():
            raise SystemExit("Missing client entrypoint")
manifest_path = launcher / "src/assets/manifest.json"
manifest = json.loads(manifest_path.read_text())
if metadata["depends"]["minecraft"] != manifest["minecraft"]["version"]:
    raise SystemExit("JAR Minecraft target does not match launcher")
if metadata["depends"]["fabricloader"] != ">=" + manifest["minecraft"]["loaderVersion"]:
    raise SystemExit("JAR Fabric Loader target does not match launcher")
if metadata["depends"]["java"] != ">=" + str(manifest["minecraft"]["javaMajor"]):
    raise SystemExit("JAR Java target does not match launcher")
api = [m for m in manifest["mods"] if m["id"] == "fabric-api"]
if len(api) != 1 or metadata["depends"]["fabric-api"] != ">=" + api[0]["version"].split("+", 1)[0]:
    raise SystemExit("JAR Fabric API target does not match launcher")
pin = {"id": "luminants", "version": metadata["version"], "url": "bundled:luminants",
       "sha512": hashlib.sha512(data).hexdigest(), "size": len(data)}
old = [m for m in manifest["mods"] if m["id"] == "luminants"]
if len(old) > 1 or any(m["url"].lower().startswith("bundled:") and m["id"] != pin["id"] for m in manifest["mods"]) or any(m["url"].lower().startswith("bundled:") for m in manifest["resourcePacks"]["managed"]):
    raise SystemExit("Invalid existing bundled mod identity")
target = launcher / "src-tauri/resources/luminants-fabric.jar"
def atomic_write(path, contents):
    path.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as f:
        temporary = pathlib.Path(f.name)
        f.write(contents)
    try:
        os.chmod(temporary, 0o644)
        os.replace(temporary, path)
    finally:
        temporary.unlink(missing_ok=True)

changed = not old or old[0]["sha512"].lower() != pin["sha512"]
if changed or manifest["revisionNumber"] < 1000:
    manifest["mods"] = [pin if m["id"] == "luminants" else m for m in manifest["mods"]] if old else manifest["mods"] + [pin]
    manifest["revisionNumber"] = max(1000, manifest["revisionNumber"] + 1)
    manifest["revision"] = f"luminants-{manifest['minecraft']['version']}-{manifest['revisionNumber']:03d}"
    atomic_write(target, data)
    atomic_write(manifest_path, (json.dumps(manifest, ensure_ascii=False, indent=2) + "\n").encode())
else:
    if old != [pin]:
        raise SystemExit("Existing bundle metadata disagrees with the same JAR hash")
    if not target.is_file() or target.read_bytes() != data:
        atomic_write(target, data)
assert target.read_bytes() == data
print(f"{manifest['revision']}: {pin['size']} bytes, SHA-512 {pin['sha512']}")
PY
python3 ../launcher/scripts/generate_fixtures.py
