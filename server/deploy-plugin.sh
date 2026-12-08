#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
test -f plugin/build/libs/colosseum-0.1.0.jar
mkdir -p plugins/LuminantsArena
./download-worldedit.sh
install -m 0644 plugin/deps/worldedit-bukkit-7.4.5.jar plugins/worldedit-bukkit-7.4.5.jar
if [[ $# -gt 0 ]]; then
  test -f "$1"
  install -m 0644 "$1" plugins/LuminantsArena/sumo.schem
fi
install -m 0644 plugin/build/libs/colosseum-0.1.0.jar plugins/LuminantsArena.jar
