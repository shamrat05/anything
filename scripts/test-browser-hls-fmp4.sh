#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname -- "$0")/.."
tmp=$(mktemp -d)
trap 'rm -rf -- "$tmp"' EXIT
compiler=(javac)
if ! command -v javac >/dev/null; then compiler=(java -m jdk.compiler/com.sun.tools.javac.Main); fi
"${compiler[@]}" -encoding UTF-8 -d "$tmp" \
  app/src/main/java/dev/fastsearch/android/Browser{Rules,DownloadProtocol,DownloadDataBudget,HlsPlan,HlsEnvelope,HlsTransfer,PublicTls,DashFragment,DashTrackStage,HlsFmp4}.java \
  app/src/test/java/dev/fastsearch/android/BrowserHlsFmp4Test.java
java -cp "$tmp" dev.fastsearch.android.BrowserHlsFmp4Test app/src/androidTest/assets/browser-dash-fixture
