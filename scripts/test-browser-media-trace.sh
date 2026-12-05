#!/usr/bin/env bash
# Host-only privacy and diagnostic lifecycle tests.
set -euo pipefail
cd "$(dirname "$0")/.."
out=$(mktemp -d)
trap 'rm -rf -- "$out"' EXIT
if command -v javac >/dev/null; then compiler=(javac); else compiler=(java -m jdk.compiler/com.sun.tools.javac.Main); fi
"${compiler[@]}" -source 8 -target 8 -Xlint:-options -d "$out" \
  app/src/main/java/dev/fastsearch/android/BrowserMediaTrace.java \
  app/src/test/java/dev/fastsearch/android/BrowserMediaTraceTest.java
java -cp "$out" dev.fastsearch.android.BrowserMediaTraceTest
