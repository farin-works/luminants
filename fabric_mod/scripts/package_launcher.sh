#!/usr/bin/env bash
set -euo pipefail

# Build a reproducible Fabric JAR and embed its exact bytes in Luminants
# Launcher. No network publishing, unpinned file URLs or external upload.
root="$(cd "$(dirname "$0")/.." && pwd)"
cd "$root"
if [ -z "$(printenv JAVA_HOME 2>/dev/null || true)" ]; then
    echo "Set JAVA_HOME to a Java 25 JDK before packaging Luminants." >&2
    exit 2
fi
if [ ! -x "$JAVA_HOME/bin/java" ] || [ ! -x "$JAVA_HOME/bin/javac" ] || \
    ! "$JAVA_HOME/bin/javac" -version 2>&1 | grep -Eq '^javac 25([.]|$)'; then
    echo "JAVA_HOME must point to a complete Java 25 JDK (including javac)." >&2
    exit 2
fi

# Fabric UI is native owo-ui; packaging must not require Node.js or pnpm.
# A clean build also guarantees old browser assets cannot survive from output.
./gradlew clean build

version="$(sed -n 's/^mod_version=//p' gradle.properties)"
if [ -z "$version" ]; then
    echo "mod_version is missing from gradle.properties" >&2
    exit 2
fi
jar="build/libs/luminants-fabric-$version.jar"
target="../launcher/src-tauri/resources/luminants-fabric.jar"
test -f "$jar"
# Compare Minecraft's font definition, Inter bytes, and fallback to the current
# source resources. A stale Gradle output must never be released silently.
python3 scripts/verify_font_bundle.py --source src/main/resources --jar "$jar"
mkdir -p ../launcher/src-tauri/resources
cp "$jar" "$target"

python3 - "$target" ../launcher/src/assets/manifest.json <<'PY'
import hashlib
import json
from pathlib import Path
import sys
import zipfile

jar = Path(sys.argv[1])
manifest_path = Path(sys.argv[2])
manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
first_party = [item for item in manifest["mods"] if item["id"] == "luminants"]
if len(first_party) != 1 or first_party[0]["url"] != "bundled:luminants":
    raise SystemExit("Manifest is missing the unique first-party bundled JAR pin")
data = jar.read_bytes()
with zipfile.ZipFile(jar) as packaged:
    names = set(packaged.namelist())
    media = 'assets/luminants/video/'
    if media + 'lobby_bg.webm' not in names:
        raise SystemExit('Fabric JAR is missing the original WebM video')
    if media + 'lobby_bg_poster.jpg' not in names:
        raise SystemExit('Fabric JAR is missing the video fallback poster')
    if 'assets/luminants/sounds/lobby_bg_matchmaking.ogg' not in names:
        raise SystemExit('Fabric JAR is missing the native looping matchmaking track')
    if any(name.startswith('assets/luminants/web/') for name in names):
        raise SystemExit('Fabric JAR still contains the browser frontend')
    if any('mcef' in name.lower() or 'jcef' in name.lower() or name.startswith('org/cef/') for name in names):
        raise SystemExit('Fabric JAR still contains a browser dependency')
new_digest = hashlib.sha512(data).hexdigest()
if first_party[0]["sha512"] != new_digest:
    manifest["revisionNumber"] += 1
    manifest["revision"] = (
        f"luminants-{manifest['minecraft']['version']}-"
        f"{manifest['revisionNumber']:03}"
    )
first_party[0]["size"] = len(data)
first_party[0]["sha512"] = new_digest
manifest_path.write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
print("Bundled Fabric JAR:", jar, "revision:", manifest["revision"],
      "size:", len(data), "SHA-512:", new_digest)
PY

python3 scripts/verify_font_bundle.py \
    --source src/main/resources \
    --jar "$jar" \
    --embedded "$target" \
    --manifest ../launcher/src/assets/manifest.json

echo "Launcher manifest and embedded JAR are synchronized. Rebuild the Launcher to distribute them."
