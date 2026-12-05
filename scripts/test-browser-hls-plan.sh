#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
tmp=$(mktemp -d)
trap 'rm -rf -- "$tmp"' EXIT
compiler=(javac)
if ! command -v javac >/dev/null; then compiler=(java -m jdk.compiler/com.sun.tools.javac.Main); fi
"${compiler[@]}" -d "$tmp" app/src/main/java/dev/fastsearch/android/Browser{Rules,DownloadProtocol,DownloadDataBudget,HlsPlan,HlsEnvelope,HlsTransfer,PublicTls}.java \
  app/src/test/java/dev/fastsearch/android/BrowserHls{PlanTest,TransferTest,BoundaryChecks}.java
java -cp "$tmp" dev.fastsearch.android.BrowserHlsTransferTest
fixture=app/src/androidTest/assets/browser-hls-fixture
java -cp "$tmp" dev.fastsearch.android.BrowserHlsBoundaryChecks "$fixture/media.m3u8" "$fixture/clip01.ts"
if [[ ${1:-} == --with-fixture ]]; then
  ffmpeg -v error -nostdin -f lavfi -i testsrc2=size=160x90:rate=10 \
    -f lavfi -i sine=frequency=440:sample_rate=44100 -t 3 \
    -c:v mpeg2video -g 10 -sc_threshold 0 -c:a aac -hls_time 1 \
    -hls_playlist_type vod -hls_segment_filename "$tmp/clip%02d.ts" "$tmp/media.m3u8"
  java -cp "$tmp" dev.fastsearch.android.BrowserHlsPlanTest "$tmp/media.m3u8" "$tmp/fixture.ts"
  ffmpeg -v error -nostdin -xerror -i "$tmp/fixture.ts" -map 0:v:0 -map 0:a:0 -f null -
  echo "PASS offline generated three-segment MPEG-TS fixture decodes with video and audio"
else
  java -cp "$tmp" dev.fastsearch.android.BrowserHlsPlanTest
fi
