#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

if ! command -v python3 >/dev/null 2>&1; then
  echo "Python 3 is required for the localhost mock server" >&2
  exit 1
fi
exec python3 scripts/prepare_mock.py "${LUMINANTS_MOCK_PORT:-8765}" --serve --fixture "${LUMINANTS_MOCK_FIXTURE:-manifest.json}" "$@"
