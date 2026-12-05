#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
work="$(mktemp -d)"
trap 'rm -rf -- "$work"' EXIT
compiler=(javac)
if ! command -v javac >/dev/null; then compiler=(java -m jdk.compiler/com.sun.tools.javac.Main); fi
"${compiler[@]}" -d "$work" app/src/main/java/dev/fastsearch/android/Browser{Rules,DownloadProtocol,DownloadDataBudget,PublicTls}.java \
  app/src/test/java/dev/fastsearch/android/BrowserManagedRouteTest.java
java -cp "$work" dev.fastsearch.android.BrowserManagedRouteTest
