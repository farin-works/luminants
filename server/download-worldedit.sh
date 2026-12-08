#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
mkdir -p plugin/deps
jar=plugin/deps/worldedit-bukkit-7.4.5.jar
hash=a383492fac6bfb4d43a257dfa7b5fc076aae503a71151b463de4fe80e6f3d5fc11209eaf4097baa115f3febf0adc40ca0a1ecda227b8439b429d0a4ba3a63a4f
if [[ ! -f "$jar" ]]; then
  tmp=$(mktemp plugin/deps/worldedit.XXXXXX)
  trap 'rm -f "$tmp"' EXIT
  curl -fLsS --max-time 120 https://cdn.modrinth.com/data/1u6JkXh5/versions/F5ea2ov3/worldedit-bukkit-7.4.5.jar -o "$tmp"
  printf '%s  %s\n' "$hash" "$tmp" | sha512sum -c -
  mv "$tmp" "$jar"
fi
printf '%s  %s\n' "$hash" "$jar" | sha512sum -c -
