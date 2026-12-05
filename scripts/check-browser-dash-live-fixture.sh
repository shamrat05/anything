#!/usr/bin/env bash
set -euo pipefail
if [[ $# != 2 && $# != 4 ]]; then
  printf '%s\n' "Usage: $0 <mpd-https-url> <absolute-snapshot-root> [video-id audio-id]" >&2
  exit 2
fi
if [[ "$2" != /* ]]; then
  printf '%s\n' 'Use an absolute scratch snapshot path.' >&2
  exit 2
fi
cd "$(dirname -- "$0")/.."
out=$(mktemp -d)
trap 'rm -rf -- "$out"' EXIT
compiler=(javac)
if ! command -v javac >/dev/null; then compiler=(java -m jdk.compiler/com.sun.tools.javac.Main); fi
"${compiler[@]}" -encoding UTF-8 -d "$out" \
  app/src/main/java/dev/fastsearch/android/{BrowserRules,BrowserDashPlan,BrowserDashFragment,BrowserDashTrackStage}.java \
  app/src/test/java/dev/fastsearch/android/BrowserDashLiveFixturePreflight.java
java -cp "$out" dev.fastsearch.android.BrowserDashLiveFixturePreflight "$@"
