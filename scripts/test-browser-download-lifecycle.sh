#!/usr/bin/env bash
# Host exercise of the actual Java lifecycle and protocol; no Android calls or network.
set -euo pipefail
cd "$(dirname "$0")/.."
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
sdk_jar="${ANDROID_COMPILE_JAR:-$sdk/platforms/android-36/android.jar}"
[[ -f "$sdk_jar" ]] || { echo 'Point ANDROID_COMPILE_JAR at the Android 36 SDK jar.' >&2; exit 1; }
if command -v javac >/dev/null; then compiler=(javac); else compiler=(java -m jdk.compiler/com.sun.tools.javac.Main); fi
tmp=$(mktemp -d)
trap 'rm -rf -- "$tmp"' EXIT
mkdir -p "$tmp/stub/android/content" "$tmp/build"
# The SDK signature-only Context cannot load on some JVMs. Only its type is
# needed: this test never constructs a Context or accesses an Android API.
printf 'package android.content; public abstract class Context {}\n' > "$tmp/stub/android/content/Context.java"
"${compiler[@]}" -d "$tmp/stub" "$tmp/stub/android/content/Context.java"
"${compiler[@]}" -source 8 -target 8 -Xlint:-options -cp "$sdk_jar" -d "$tmp/build" \
  app/src/main/java/dev/fastsearch/android/Browser{Rules,DirectDownload,DownloadProtocol,DownloadDestination,DownloadCheckpoint,PublicTls,HlsMuxer,TransferRate,TransferConditions}.java \
  app/src/main/java/dev/fastsearch/android/AacAdts.java \
  app/src/test/java/dev/fastsearch/android/Browser{DownloadLifecycle,DownloadProtocol}Test.java
java -cp "$tmp/stub:$tmp/build:$sdk_jar" dev.fastsearch.android.BrowserDownloadLifecycleTest
java -cp "$tmp/build" dev.fastsearch.android.BrowserDownloadProtocolTest
