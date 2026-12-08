# Backend security and operations

See [threat model](threat-model.md) for endpoint inventory and trust boundaries. Treat all client-supplied data as untrusted. Review new endpoint authorization, participant ownership, data exposure, idempotency, state transitions, resource limits, and negative tests as part of every change. Use `context.Context` deadlines and parameterized SQL; do not log tokens, connection strings, raw authorization headers or sensitive response bodies.

## Production gates

- Supply `APP_ENV=production`, a random independent `SERVER_API_KEY` (at least 32 bytes; use a CSPRNG), `DATABASE_URL` with strong password and `sslmode=verify-full`, and `REDIS_URL` with strong password and verified `rediss://` TLS. Production Compose is not supplied; the checked-in Compose file is a development environment only. The API fails startup on known-insecure production values. Use separate runtime and migration roles with minimum required grants as deployment architecture permits; the current binary auto-applies migrations, so plan operator-controlled migrations before separating roles.
- Use a TLS reverse proxy, WSS/HTTPS only, private ingress for `/internal`, private PostgreSQL/Redis networks and Redis ACLs, no public database/Redis port. Set `TRUSTED_PROXY_CIDRS` to actual ingress addresses only; the ingress must append/overwrite X-Forwarded-For correctly and prevent direct public bypass. Empty means ignore forwarding headers. Optional `METRICS_TOKEN` must be distinct; production metrics are disabled when absent.
- `SESSION_TTL` default 15m (max 1h), `SESSION_PROOF_TTL` default/max 24h, `AUTH_CHALLENGE_TTL` default 30s (max 2m). Migration 00003 intentionally invalidates existing sessions lacking proof age. Clients must perform fresh Ely.by proof; refresh cannot indefinitely prolong a bearer. Migration 00004 backfills ticket IDs and aborts if historical duplicates are present; investigate with owner before deployment. Redis queue entries from the old layout may require rejoining; do not flush production Redis.
- HTTP 16KiB decoded bodies, 16KiB WS message/header limits, 256 concurrent regular HTTP requests, 2000 WS connections globally / 32 per source, 60 auth operations per source/minute and 10/socket, unauthenticated sockets 60s, 180 messages/socket/minute. Source budgets group IPv6 addresses by /64 prefix to prevent address rotation, while IPv4 remains per address. HTTP public and internal source budgets are separate (150/100 per min); assess NAT and IPv6 prefix sharing under realistic load before increasing them. PostgreSQL pool capped at 32; Redis pool capped at 32; bounded deadlines. Edge limits still required.
- Use a separate bootstrap key, restrict provisioning and internal network. Store credentials outside Git/images. Rotate exposed credentials and invalidate sessions through an operator-controlled incident procedure. Back up PostgreSQL and validate restore. Configure storage/retention, log rotation, metrics alerts, and load testing. Do not expose pprof or debug endpoints.

## Revoke a game-server credential

`gameservers.Service.Revoke(ctx, serverID, operator, reason)` is the operator-only application service method. There is deliberately no HTTP revocation endpoint. For incident response without a dedicated operator console, an authorized database operator can perform the equivalent atomic update and audit insert below using a restricted administrative connection. Configure `psql` authentication through `PGSERVICE`/`PGPASSFILE` or another secure PostgreSQL client configuration; do not paste a password into the shell command. Substitute an actual server UUID, operator identifier, and incident reason:

```sh
psql -X -v ON_ERROR_STOP=1 \
  -v server_id='00000000-0000-0000-0000-000000000000' \
  -v operator='incident-responder' \
  -v reason='credential compromise' <<'SQL'
BEGIN;
WITH revoked AS (
  UPDATE game_servers
  SET revoked_at = clock_timestamp(), status = 'OFFLINE'
  WHERE id = :'server_id'::uuid AND revoked_at IS NULL
  RETURNING id
)
INSERT INTO admin_audit_log(action, target_type, target_id, details)
SELECT 'SERVER_CREDENTIAL_REVOKED', 'GAME_SERVER', id::text,
       jsonb_build_object('operator', :'operator'::text, 'reason', :'reason'::text)
FROM revoked;
COMMIT;
SELECT id, status, revoked_at FROM game_servers WHERE id = :'server_id'::uuid;
SQL
```

The revoked timestamp is permanent; repeat revocations do not create duplicate audit entries. A revoked credential cannot heartbeat, add arenas, receive assignments or submit authoritative match callbacks. The maintenance sweep cancels outstanding assigned matches as technical failures without Elo. Provision a replacement server with a fresh credential, and investigate any affected matches; do not clear `revoked_at` or reuse the compromised secret.

## Local reproducible security gates

Install exact scanner versions using the same pinned `go install` commands in `.github/workflows/backend-security.yml` (from the repository root). Trivy 0.77.0 comes from the official release; verify its published SHA-256 before installing. Keep tools on PATH, never source production `.env`.

Use disposable PostgreSQL/Redis, set DATABASE_URL and REDIS_URL to those local services; the test suite creates isolated schemas and uses a dedicated Redis logical DB. Run `backend/scripts/security-check.sh` from the repo root. Use `go test -p 1 -count=1 -race ./...` inside backend for all packages and integration, `go test ./internal/transport -run '^$' -fuzz FuzzDecode -fuzztime 5s -parallel 2` and similarly `./internal/netpolicy -fuzz FuzzClientIP`. Never run live Ely.by tests without owner authorization. CI uses isolated service containers and no production secrets.

For containers run `trivy config backend/deployments`, build local test images and run `trivy image --severity HIGH,CRITICAL --exit-code 1 IMAGE` on every runtime image. Review known issues for actual reachability; refresh patched base images and rerun tests, do not hide findings. Use Gitleaks with redaction. Store detailed unresolved findings and raw scanner reports locally outside tracked files.

## Skill provenance

Project-local Codex skills were copied from samber/cc-skills-golang `545e9d9aaf00df6a5ac8ff6c7bb3f977a6621bbf` using pinned skills CLI 1.10.1 (pnpm equivalent to npx, install scripts disabled), openai/codex-security `96a8bd593137a3f15fd1f446ac1fdcb4f3ff38f4` (four audit/validation/fix skills and shared references), and openai/skills `49f948faa9258a0c61caceaf225e179651397431` (security-best-practices, security-threat-model). Only checked instructions/references were installed for the latter two; no managed scan or external upload was invoked. The project-specific skill is `.agents/skills/luminants-backend-security/SKILL.md`.
