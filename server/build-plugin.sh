#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/plugin"
../download-worldedit.sh
: "${JAVA_HOME:?Set JAVA_HOME to a Java 25 JDK}"
test -x "$JAVA_HOME/bin/javac"
javac_version="$("$JAVA_HOME/bin/javac" -version 2>&1)"
if [[ "$javac_version" != "javac 25"* ]]; then
    echo "Java 25 JDK is required; found $javac_version" >&2
    exit 1
fi
if [[ -x ./gradlew && -f gradle/wrapper/gradle-wrapper.jar && -f gradle/wrapper/gradle-wrapper.properties ]]; then
    if ! grep -q '^distributionSha256Sum=' gradle/wrapper/gradle-wrapper.properties; then
        echo "The independent server Gradle wrapper must pin distributionSha256Sum" >&2
        exit 1
    fi
    exec ./gradlew --offline build
fi
if ! command -v gradle >/dev/null 2>&1; then
    echo "Install verified Gradle 9.1+ or provision a server-owned plugin/gradlew wrapper" >&2
    exit 1
fi
gradle_version="$(gradle --version | awk '/^Gradle / {print $2; exit}')"
if [[ ! "$gradle_version" =~ ^([0-9]+)\.([0-9]+) ]]; then
    echo "Cannot verify installed Gradle version" >&2
    exit 1
fi
gradle_major="${BASH_REMATCH[1]}"
gradle_minor="${BASH_REMATCH[2]}"
if (( gradle_major < 9 || (gradle_major == 9 && gradle_minor < 1) )); then
    echo "Gradle 9.1+ is required for Java 25; found $gradle_version" >&2
    exit 1
fi
exec gradle --offline build
