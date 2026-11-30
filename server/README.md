# Luminants development Purpur 26.2 server

This is a separate **optional local Purpur server** for future match/plugin testing. The lobby itself does not connect to any server, and no Purpur plugin, match queue or AFK server is implemented here.

Download the official 26.2 release with `./download.sh`, then run `JAVA_BIN=/path/to/java25 ./start.sh`. `JAVA_BIN` defaults to `java`, and `SERVER_MEMORY_MB` defaults to 2048. The downloaded JAR is local/ignored by Git; its SHA-256 is in `purpur-26.2.jar.sha256`. The official [Purpur API](https://api.purpurmc.org/v2/purpur/26.2/latest/download) provides the version-pinned download.

Purpur requires you to read and manually accept the Minecraft server EULA before it can start. On first run it typically creates `eula.txt` with `eula=false`; if you agree, set that to `true` yourself. The scripts never change EULA, account authentication or online-mode. Shut down an interactive server by typing `stop` in its terminal. Runtime state, plugin files and generated worlds are ignored. This directory is not connected to the Luminants backend.
