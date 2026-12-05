#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname -- "$0")/.."
out=$(mktemp -d)
trap 'rm -rf -- "$out"' EXIT
compiler=(javac)
if ! command -v javac >/dev/null; then compiler=(java -m jdk.compiler/com.sun.tools.javac.Main); fi
"${compiler[@]}" -encoding UTF-8 -d "$out" \
  app/src/main/java/dev/fastsearch/android/Browser{Rules,DownloadProtocol,DownloadDataBudget,HlsPlan,HlsEnvelope,HlsTransfer,PublicTls,DashPlan,DashTransport}.java \
  app/src/test/java/dev/fastsearch/android/BrowserDashTransportTest.java
java -cp "$out" dev.fastsearch.android.BrowserDashTransportTest
