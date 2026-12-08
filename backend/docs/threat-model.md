# Luminants backend threat model — Project Aegis

Scope: Go modular monolith in backend, PostgreSQL (durable authority), Redis (ephemeral coordination), REST, WebSocket, Ely.by session proof and game-server HTTP contract. The repository contains Launcher/Fabric; a trusted Purpur implementation and live gameplay verification are not established. No production systems or live player data were assessed.

## Boundaries and assets

| Boundary / entry point | Trust decision | Protected assets / operations |
|---|---|---|
| Internet -> TLS ingress -> HTTP / WS | Untrusted, including modified clients; verified proxy CIDRs only | Session tokens, challenge proof, preferences, match participation, service availability |
| Backend -> Ely.by session/hasJoined | Configured provider, authenticated TLS, no redirects; short timeout | Verified provider UUID/name, not Minecraft purchase or client integrity |
| Backend -> PostgreSQL | Private authenticated TLS in production; durable authority | Player/identity/session digests, sanctions, match state, rating ledger, arena ownership, credential digests |
| Backend -> Redis | Private authenticated TLS in production; ephemeral and bounded | One-time challenges/permits, queue tickets, presence, rate counters |
| Operator -> server registration | Separate strong bootstrap credential, private network | Game-server provisioning; not a player capability |
| Assigned game server -> internal callbacks | Server credential + match assignment + state + heartbeat | Start, connection events, finish/disconnect, technical failure, Elo |
| Repository / CI -> artifacts | Pinned tools/actions, dependency and secret scans; no production secrets | Source, dependencies, build configuration, credentials |

Adversaries: anonymous user, authenticated player, modified Launcher/Fabric, arbitrary HTTP/WS client, stolen or expired player session, compromised game server, and compromised proxy/DB/Redis/operator credentials. Treat UUIDs, nicknames, payloads and forwarded headers from clients as attacker-controlled. A compromised assigned server can still fabricate gameplay for its assigned matches; verifying physical game state requires a trusted implemented server integration. Limit blast radius, monitor, revoke and investigate rather than relying on an unimplemented client attestation scheme.

## Endpoint inventory (v1)

| Endpoint(s) | Authorization | Effect / data |
|---|---|---|
| GET /health/live, /health/ready | Public, bounded, generic status | Liveness and dependency health |
| GET /metrics | Dev public; production distinct metrics bearer or disabled | Aggregate counters |
| GET /v1/modes, /v1/seasons/current | Public | Mode and active season data |
| GET /v1/players/{id}, /ratings, /matches | Public by current product contract | Public profile, ranked statistics and history; no credential/identity table access |
| GET /v1/leaderboards/{mode}, /players/{playerId}/position | Public | Paginated leaderboard/rank |
| GET /v1/me; PATCH /v1/me/preferences | Player session, identity derived from token | Own account data / own country preference |
| GET /v1/matches/{id} | Session + participant | Private match state |
| POST /v1/matches/{id}/connect-permit | Session + accepted participant + ready match | Short one-use permit for assigned server |
| POST /v1/sessions/refresh, /revoke | Valid bearer | Atomic session rotation / revocation |
| GET /v1/realtime | WS upgrade; authenticated commands | Challenge, verify, resume; snapshot, queue join/leave, own match accept/decline; participant-scoped event replay; ping |
| POST /internal/v1/servers/register | Operator bootstrap only | Provision game-server identity and credential |
| POST /internal/v1/servers/heartbeat, /arenas; GET /assignments | Game-server bearer | Own heartbeat, arena management, assignments |
| POST /internal/v1/matches/{id}/player-connected, /events, /start, /finish, /disconnect, /verify-permit, /server-failure | Game-server bearer + assigned match + state/participant checks | Game callbacks, permit redemption, technical or rated result |

No public administrative sanction/role/rating-write endpoints exist. Sanctions are service-side operations. Public profile/history access is intentional; product privacy changes require an explicit visibility model. The server credential is not a substitute for independent Minecraft online-mode identity checks.

## Invariants and verification

1. Identity comes only from provider proof; challenge one-use and session refresh cannot extend external proof age. Tokens are random, stored hashed, never logged. Sanctions, expiry and revocation fail closed.
2. One identity per socket; participant-filtered replay and per-operation session checks. Bounded admission, timeouts, payloads, and batch writes. Origin verification is enabled by the WS library; native clients are allowed without Origin.
3. PostgreSQL row locks and uniqueness constraints are authoritative for consumed queue tickets and one-time match/rating results. Redis atomic operations handle short-lived coordination; stale permits/queue tickets must not create extra rating changes. Match start/finish and event callbacks require assignment and allowed states.
4. SQL arguments are bound parameters; SQL identifiers used by tests are quoted. No external user controls SQL syntax or Ely.by base URL. Production secrets are explicit, TLS certificate checks enabled, and internal service traffic isolated.
5. Layered request budgets limit single-source/connection consumption. DDoS at transport/network level still requires ingress enforcement, capacity testing and monitoring. Database/match history growth requires retention planning and backups.

Residual gates: prove live Ely.by join/hasJoined and complete Fabric/Purpur permit exchange before release; verify gameplay evidence, ingress policy, least-privilege database roles/Redis ACLs, credential management, load and failover in a dedicated staging environment. Do not infer production safety from local tests.
