#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname -- "$0")/.."
out=$(mktemp -d)
trap 'rm -rf -- "$out"' EXIT
jar=third_party/re2j/re2j-1.8.jar
echo '7b52c72156dd7f98b3237a5b35c1d34fba381b21048c89208913ad80a45dfbd7  third_party/re2j/re2j-1.8.jar' | sha256sum -c -
runtime=(java)
compiler=(javac)
compat=(--release 8)
if [[ -n ${JAVA_HOME:-} && -x $JAVA_HOME/bin/javac ]]; then
  runtime=("$JAVA_HOME/bin/java")
  compiler=("$JAVA_HOME/bin/javac")
elif ! command -v javac >/dev/null; then
  # A runtime image can expose javac but omit the full JDK's historical ct.sym API signatures.
  compiler=(java -m jdk.compiler/com.sun.tools.javac.Main)
  compat=(-source 8 -target 8)
  echo 'Using the runtime compiler; set JAVA_HOME to a full JDK to check Java 8 APIs.' >&2
fi
"${compiler[@]}" "${compat[@]}" -encoding UTF-8 -Xlint:all,-options -cp "$jar" -d "$out" \
  app/src/main/java/dev/fastsearch/android/{BrowserRules,BrowserAdFilter}.java \
  app/src/test/java/dev/fastsearch/android/BrowserRulesTest.java
"${runtime[@]}" -cp "$out:$jar" dev.fastsearch.android.BrowserRulesTest
"${runtime[@]}" -cp "$out:$jar" dev.fastsearch.android.BrowserRulesTest --ad-styles | node scripts/test-browser-ad-filters.js
