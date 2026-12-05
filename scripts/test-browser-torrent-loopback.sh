#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
work="$(mktemp -d)"
trap 'rm -rf -- "$work"' EXIT
javac --release 8 -encoding UTF-8 -d "$work" \
  app/src/main/java/dev/fastsearch/android/Browser{TorrentIntake,TorrentPiecePlan}.java \
  app/src/torrentQa/java/dev/fastsearch/android/BrowserTorrentLoopback{Receiver,Seeder}.java \
  scripts/host/BrowserTorrentLoopbackTest.java
timeout 32s java -cp "$work" dev.fastsearch.android.BrowserTorrentLoopbackTest
