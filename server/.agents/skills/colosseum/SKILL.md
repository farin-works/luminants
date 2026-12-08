---
name: colosseum
description: Implement and test the Purpur match server, arena worlds and trusted backend callbacks.
---
Read backend/docs/purpur-contract.md and server/README.md. Bukkit world/entity changes run on the server thread; HTTP calls run off-thread. Admit only the authenticated UUID matching a consumed permit. Keep synthetic participants in test scope and never represent a mannequin as an authenticated Player. A slot is advertised ready only after world preparation and after released-match cleanup. Use Java 25 build and policy tests, preserve EULA and authentication.
