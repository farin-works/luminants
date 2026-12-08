---
name: luminants-backend-security
description: Required security invariants and local regression gates for Luminants Go backend, Ely.by, realtime, matchmaking, and game-server callbacks.
---

Read root and backend AGENTS.md, backend/docs/security.md, backend/docs/threat-model.md and the actual API contracts before changing security-sensitive code. Use the applicable installed Go security/database/testing skills. Never treat Launcher or Fabric as trusted because of their branding or client integrity checks.

- Identity: backend player UUID is derived from verified Ely.by identity; nickname and client UUID are not proof. A challenge is single-use, socket-bound, short-lived. Refresh rotates the token and never extends the proof deadline. Store only digests; reject expired, revoked, or sanctioned sessions. New WS identity requires a new connection.
- Authorization: use server-derived player identity; verify object ownership in the service/database. Separate public read data, private participant state and operator/server operations. Default deny. Revalidate authenticated sockets before protected operations and event replay.
- Competition: only an assigned, live, authenticated game server may submit a result. Enforce participant/state checks, single-use queue tickets and permits, and one atomic rating transaction per match. Preserve the documented Elo formula. A server callback is not proof that Minecraft gameplay occurred.
- Resource limits: bounded request/message sizes, concurrency, rate limits, SQL/Redis contexts and replay windows. Trust forwarding headers only from explicitly configured ingress CIDRs. Keep Redis writes atomic and expiring where appropriate. No sensitive data in logs.
- Infrastructure: production requires distinct cryptographically random credentials, verified TLS to storage/provider, WSS/HTTPS ingress, private internal endpoints, and isolated DB/Redis. Report compromised credentials for owner rotation; never deploy or use real accounts in tests unless specifically authorized.
- Validation: reproduce locally with synthetic fixtures; add regression tests asserting state, not just status codes; run backend/scripts/security-check.sh against disposable databases. No broad suppressions. Review changes independently. Keep unresolved findings in a private local report, never in public Git history.
