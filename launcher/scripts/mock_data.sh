#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

# Only the public desktop OAuth identifiers are exported to the build process.
# Client secrets in .env must never be compiled into a native PKCE application.
if [[ -f .env ]]; then
  while IFS='=' read -r key value || [[ -n "$key" ]]; do
    case "$key" in
      LUMINANTS_MICROSOFT_CLIENT_ID|LUMINANTS_MICROSOFT_REDIRECT_URI)
        printf -v "$key" '%s' "$value"
        export "$key"
        ;;
    esac
  done < .env
fi

if ! command -v python3 >/dev/null 2>&1; then
  echo "Python 3 is required for the localhost mock server" >&2
  exit 1
fi
unset LUMINANTS_MICROSOFT_CLIENT_SECRET
exec python3 scripts/prepare_mock.py "${LUMINANTS_MOCK_PORT:-8765}" --serve --fixture "${LUMINANTS_MOCK_FIXTURE:-manifest.json}" "$@"
