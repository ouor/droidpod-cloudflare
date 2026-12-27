#!/usr/bin/env bash
# Runs the tests of the Cloudflare Tunnel code that needs nothing from the
# Android SDK, on a plain JVM, like ../test.sh does for upstream's code.
set -euo pipefail

DIR="$(cd "$(dirname "$0")" && pwd)"
OUT="$DIR/../build/cloudflare-test"
PKG="$DIR/../src/me/hyunseob/droidpod"
if [ -n "${JAVA_HOME:-}" ]; then export PATH="$JAVA_HOME/bin:$PATH"; fi

rm -rf "$OUT"
mkdir -p "$OUT"
javac -encoding UTF-8 -Xlint:-options -d "$OUT" \
  "$PKG/BridgeState.java" "$PKG/CloudflareRules.java" "$PKG/SafeUrls.java" \
  "$PKG/TsEvents.java" "$PKG/UiStrings.java" "$PKG/UpdateRules.java" "$PKG/browser/HostNames.java" \
  "$DIR/test/CloudflareRulesTest.java"
java -ea -Ddroidpod.res.dir="$DIR/../res" -cp "$OUT" me.hyunseob.droidpod.CloudflareRulesTest
