#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname -- "$0")/.."
out=$(mktemp -d)
trap 'rm -rf -- "$out"' EXIT
main=app/src/main/java/dev/fastsearch/android
fixture=app/src/test/java/dev/fastsearch/android/BrowserTorrentTransferCoordinatorTest.java
if [[ -n "${JAVA_HOME:-}" && -x "$JAVA_HOME/bin/javac" ]]; then
    compiler=("$JAVA_HOME/bin/javac" --release 8)
    java_cmd=("$JAVA_HOME/bin/java")
elif command -v javac >/dev/null; then
    compiler=(javac --release 8)
    java_cmd=(java)
else
    printf 'Run with a JDK providing javac and java.\n' >&2
    exit 2
fi
"${compiler[@]}" -encoding UTF-8 -d "$out" \
    "$main/BrowserRules.java" "$main/BrowserDownloadProtocol.java" \
    "$main/BrowserTorrentIntake.java" "$main/BrowserTorrentTransferCoordinator.java" "$fixture"
"${java_cmd[@]}" -cp "$out" dev.fastsearch.android.BrowserTorrentTransferCoordinatorTest
