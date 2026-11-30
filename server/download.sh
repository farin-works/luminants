#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
url='https://api.purpurmc.org/v2/purpur/26.2/latest/download'
curl --fail --location --retry 3 --output purpur-26.2.jar.part "$url"
mv purpur-26.2.jar.part purpur-26.2.jar
sha256sum purpur-26.2.jar > purpur-26.2.jar.sha256
echo 'Purpur 26.2 downloaded from official API; checksum saved locally.'
