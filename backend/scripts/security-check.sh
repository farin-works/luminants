#!/usr/bin/env bash
# Only isolated test database/Redis endpoints may be supplied. Never source .env.
set -euo pipefail
cd "$(dirname "$0")/.."
: "${DATABASE_URL:?set disposable test PostgreSQL URL}"
: "${REDIS_URL:?set disposable test Redis URL}"
export TEST_DATABASE_URL="$DATABASE_URL" TEST_REDIS_URL="$REDIS_URL"
unset ELYBY_LIVE_USERNAME ELYBY_LIVE_SERVER_ID ELYBY_LIVE_EXPECTED_UUID
export APP_ENV=test
for tool in govulncheck gosec staticcheck golangci-lint gitleaks osv-scanner; do command -v "$tool" >/dev/null || { echo "Missing $tool; see docs/security.md" >&2; exit 1; }; done
go mod verify
go vet ./...
go test -p 1 -count=1 ./...
go test -p 1 -count=1 -race ./...
go build ./...
govulncheck ./...
# Scan runtime Go packages explicitly; vendored agent skills contain non-Go examples.
gosec ./cmd/... ./internal/...
staticcheck ./...
golangci-lint run
osv-scanner scan source --lockfile go.mod
(cd .. && gitleaks git --redact=100 --config "$PWD/backend/.gitleaks.toml" --log-opts='--all' .)
# Scan the current tracked and untracked non-ignored source, while excluding
# developer .env files and other paths ignored by Git. A separate temporary
# copy prevents a scanner from reading local secrets outside the source set.
source_tree="$(mktemp -d)"
trap 'rm -rf "$source_tree"' EXIT
git ls-files --cached --others --exclude-standard -z -- . \
  | tar --null -T - -cf - \
  | tar -xf - -C "$source_tree"
gitleaks dir --redact=100 --config "$PWD/.gitleaks.toml" "$source_tree"
