# Ely.by login proof

The backend issues a random, positive 40-character hexadecimal serverId, bound to a Minecraft username in Redis with an expiry. The client uses its existing Ely.by access token and selected profile UUID to POST to https://authserver.ely.by/session/join with accessToken, selectedProfile and serverId. It must receive HTTP 204 before submitting challenge_id to the backend. The backend atomically consumes the challenge with Redis GETDEL (Redis 6.2+), calls https://authserver.ely.by/session/hasJoined with username and serverId, and trusts only the returned UUID and matching name. A failed attempt consumes the challenge; request a fresh challenge and perform join again.

No Ely.by token is submitted to or stored by the backend. Challenge IDs and backend session tokens must be treated as secrets. Use TLS for the backend API. Rate-limit challenge and verification requests at transport level.

References:
- https://docs.ely.by/en/minecraft-auth.html
- https://yushijinhun.github.io/authlib-injector/en/yggdrasil-server-technical-specification.html

Ely.by documents the join and hasJoined endpoints; the Yggdrasil technical specification treats serverId as arbitrary. Mock tests verify request and response handling. A successful live round trip with an authenticated Ely.by test account is still required before release; do not infer provider acceptance from mocks. If unsupported, the documented alternative is an actual online-mode Minecraft login through an Ely.by-enabled trusted server, with a backend challenge linked to the authenticated connection, or Ely.by OAuth2 with an appropriately registered application. Neither alternative is implemented here.

Manual opt-in provider check: immediately after performing `session/join` with a real Ely.by-enabled Minecraft identity, run `ELYBY_LIVE_USERNAME=<name> ELYBY_LIVE_SERVER_ID=<serverId> ELYBY_LIVE_EXPECTED_UUID=<ely-uuid> go test -run TestLiveElyHasJoined -v ./tests/integration`. The environment values describe the proof attempt; never provide the access token. A successful `hasJoined` alone cannot demonstrate that the client can call `join` outside the Minecraft handshake; verify both steps in the actual client before removing this release gate.
