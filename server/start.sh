#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
if [[ ! -f purpur-26.2.jar ]]; then
  echo "Missing purpur-26.2.jar. Run ./download.sh first."
  exit 1
fi
java_binary="${JAVA_BIN:-java}"
memory_mb="${SERVER_MEMORY_MB:-2048}"
agent_args=()
if [[ "${LUMINANTS_ELY_AUTH:-0}" == 1 ]]; then
  : "${AUTHLIB_AGENT_JAR:?Set path to launcher-managed authlib-injector 1.2.8}"
  test -f "$AUTHLIB_AGENT_JAR"
  actual=$(sha256sum -- "$AUTHLIB_AGENT_JAR")
  [[ "${actual%% *}" == 9c7f4343e6c82034958ffb48c14a2cb0c85928be7283103ce17da00c6d5a7b10 ]] || { echo "Invalid authlib-injector hash"; exit 1; }
  if [[ -f server.properties ]] && ! grep -qx 'online-mode=true' server.properties; then
    echo "Ely.by authentication requires online-mode=true"; exit 1
  fi
  agent_args+=("-javaagent:$AUTHLIB_AGENT_JAR=ely.by")
fi
exec "$java_binary" "${agent_args[@]}" "-Xms512M" "-Xmx${memory_mb}M" -jar purpur-26.2.jar --nogui
