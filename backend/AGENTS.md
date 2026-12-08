# Backend agent instructions (Go)

Applies to `backend/**`. Read [`../AGENTS.md`](../AGENTS.md) first.

## Skills selection

Before a Go task, inspect `.agents/skills/`. For multi-area work, start with `.agents/skills/go-skills-router/SKILL.md`, then read the relevant **installed** skills. For a focused task, read the corresponding skill directly:

| Task | Skills to read |
|---|---|
| HTTP endpoints / OpenAPI | `go-api-design`, `go-openapi`, `go-test-quality` |
| DB/migrations/transactions/Elo | `go-database`, `supabase-postgres-best-practices` |
| Redis queues, TTL, sessions | `redis-core`, `redis-connections`, `redis-security` |
| Goroutines, WS lifecycle, races | `go-concurrency-review`, `go-context`, `go-test-quality` |
| Authentication/internal APIs | `go-security-audit`, `go-defensive-coding`, `go-api-design` |
| Docker/deployment | `docker-compose-patterns`, `docker-build-strategies` |
| Tests/CI | `go-test-quality`, `go-test-table-driven`, `go-ci` |

Choose only relevant skills; verify a `SKILL.md` exists before using it. Router references to missing skills are not instructions to invent or install them.

## Architecture and correctness

- Respect `README.md`, `docs/architecture.md`, `api/openapi.yaml`, `docs/fabric-contract.md`, and `docs/purpur-contract.md` when changing the affected domain.
- One modular Go backend, PostgreSQL authoritative for finished matches/Elo, Redis for temporary state. Keep external adapters and tests distinct from domain logic.
- Ely.by challenge verification is **not yet live-proven**; keep isolated adapters and mocked integration tests, and never claim real identity validation without a real provider test.
- Only a trusted game-server event can finalize a match. Client events and WebSocket connection state alone cannot award Elo or declare a technical loss.
- Match finalization must be atomic/idempotent and resistant to race conditions. Track disconnects separately from game-server failures.
- Use secrets only via config; `.env.example` is a template, never production credentials.
- Follow `assets/Luminants_Rating_System.md` for rank thresholds, calibration, and the five independent modes.

## Checks

From `backend/`: `go test ./...`, `go test -race ./...`, `go vet ./...`, `go build ./...`. Run DB/Redis integration tests only against disposable development resources. Update OpenAPI and contract docs when event shapes or endpoints change.

## Security changes

Read the project skill `.agents/skills/luminants-backend-security/SKILL.md` from the repository root and `backend/docs/security.md` and `backend/docs/threat-model.md` before changes to authorization, state transitions, storage, or transport.
