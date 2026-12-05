#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
work="$(mktemp -d)"
trap 'rm -rf -- "$work"' EXIT
compiler=(javac)
if ! command -v javac >/dev/null; then compiler=(java -m jdk.compiler/com.sun.tools.javac.Main); fi
"${compiler[@]}" -d "$work" app/src/main/java/dev/fastsearch/android/Browser{Rules,DownloadProtocol,DownloadDataBudget,PublicTls}.java \
  app/src/test/java/dev/fastsearch/android/BrowserDownload{Protocol,DataBudget,Tls}Test.java app/src/test/java/dev/fastsearch/android/BrowserLiveFixtureGateTest.java
java -cp "$work" dev.fastsearch.android.BrowserDownloadProtocolTest
java -cp "$work" dev.fastsearch.android.BrowserDownloadDataBudgetTest
keytool -genkeypair -storetype PKCS12 -keystore "$work/fixture.p12" -storepass fixture-test -keyalg RSA \
  -alias loopback -validity 2 -dname 'CN=download.example.com' \
  -ext SAN=IP:127.0.0.1,DNS:download.example.com >/dev/null
java -cp "$work" dev.fastsearch.android.BrowserDownloadTlsTest "$work/fixture.p12"
java -cp "$work" dev.fastsearch.android.BrowserLiveFixtureGateTest
