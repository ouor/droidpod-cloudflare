#!/usr/bin/env bash
# Runs the tests of the app code that needs nothing from the Android SDK, on
# a plain JVM: no emulator, no SDK, no test framework. Then, when Go is
# installed, lets tsfunnel's tests talk to the Java end of the local link.
set -euo pipefail

DIR="$(cd "$(dirname "$0")" && pwd)"
OUT="$DIR/build/jvm-test"
PKG="$DIR/src/me/hyunseob/droidpod"

if [ -z "${JAVA_HOME:-}" ] && [ "$(uname -s)" = "Darwin" ]; then
  for candidate in \
    /opt/homebrew/opt/openjdk@{17,25}/libexec/openjdk.jdk/Contents/Home \
    /usr/local/opt/openjdk@{17,25}/libexec/openjdk.jdk/Contents/Home \
    "$(/usr/libexec/java_home -v 17+ 2>/dev/null || true)"; do
    if [ -n "$candidate" ] && [ -x "$candidate/bin/javac" ]; then
      JAVA_HOME="$candidate"
      break
    fi
  done
fi
if [ -n "${JAVA_HOME:-}" ]; then
  [ -x "$JAVA_HOME/bin/javac" ] || { echo "JAVA_HOME=$JAVA_HOME has no bin/javac." >&2; exit 1; }
  export JAVA_HOME
  export PATH="$JAVA_HOME/bin:$PATH"
fi
command -v javac >/dev/null 2>&1 || { echo "javac not found. Install JDK 17 or newer, or set JAVA_HOME." >&2; exit 1; }

rm -rf "$OUT"
mkdir -p "$OUT"
# Only the sources that import nothing from android.* can be listed here.
# The language and the library of Java 17, as in the APK, whatever JDK this is.
javac -encoding UTF-8 --release 17 -Xlint:-options -d "$OUT" \
  "$PKG/Alerts.java" \
  "$PKG/BrowserAddress.java" \
  "$PKG/BrowserViewport.java" \
  "$PKG/BridgeState.java" \
  "$PKG/FileRules.java" \
  "$PKG/GuardText.java" \
  "$PKG/ListMerge.java" \
  "$PKG/LocalLink.java" \
  "$PKG/MainUi.java" \
  "$PKG/VolumePause.java" \
  "$PKG/OperationLog.java" \
  "$PKG/SafeUrls.java" \
  "$PKG/Selector.java" \
  "$PKG/SensitiveApps.java" \
  "$PKG/SetupExtras.java" \
  "$PKG/StatusIssues.java" \
  "$PKG/TsEvents.java" \
  "$PKG/UiStrings.java" \
  "$PKG/UpdateRules.java" \
  "$PKG/browser/BrowserException.java" \
  "$PKG/browser/BrowserSessionManager.java" \
  "$PKG/browser/BrowserUrls.java" \
  "$PKG/browser/DevToolsRules.java" \
  "$PKG/browser/FramePump.java" \
  "$PKG/browser/HostNames.java" \
  "$PKG/browser/PageExpression.java" \
  "$PKG/browser/ManagedBrowserEngine.java" \
  "$PKG/browser/UnavailableBrowserEngine.java" \
  $(find "$DIR/test" "$DIR/test-shared" -name "*.java")
java -ea -Ddroidpod.res.dir="$DIR/res" -cp "$OUT" me.hyunseob.droidpod.Tests

if command -v go >/dev/null 2>&1; then
  (cd "$DIR/../tsfunnel" && DROIDPOD_LINK_JAVA_CP="$OUT" go test -count=1 -run 'TestLocalLinkJavaInterop' -v .)
else
  echo "go not found: skipped the Go <-> Java local link check."
fi
