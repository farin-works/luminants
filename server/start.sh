#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
if [[ ! -f purpur-26.2.jar ]]; then
  echo "Missing purpur-26.2.jar. Run ./download.sh first."
  exit 1
fi
java_binary="${JAVA_BIN:-java}"
memory_mb="${SERVER_MEMORY_MB:-2048}"
exec "$java_binary" "-Xms512M" "-Xmx${memory_mb}M" -jar purpur-26.2.jar --nogui
