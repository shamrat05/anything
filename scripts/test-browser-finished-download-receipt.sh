#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
out="$(mktemp -d)"
trap 'rm -rf -- "$out"' EXIT
javac -d "$out" \
  app/src/main/java/dev/fastsearch/android/BrowserFinishedDownloadReceipt.java \
  app/src/test/java/dev/fastsearch/android/BrowserFinishedDownloadReceiptTest.java
java -cp "$out" dev.fastsearch.android.BrowserFinishedDownloadReceiptTest
