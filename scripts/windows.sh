#!/usr/bin/env bash
# Builds and tests this fork on Windows, from Git Bash. Upstream's scripts
# expect macOS or Linux, so they run unchanged on a copy with LF line endings
# and with small stand-ins for the tools that behave differently here.
#
#   scripts/windows.sh build           signed arm64 APK in android-app/build/
#   scripts/windows.sh test            all tests of the working tree
#   scripts/windows.sh test v0.14.0    the same, and lists what fails here but
#                                      not in that upstream release
#
# Environment (all optional):
#   ANDROID_HOME   Android SDK (default: %LOCALAPPDATA%\Android\Sdk)
#   TEST_JDK       OpenJDK 25 or newer (default: one in .jdk/ here, ~/.gradle/jdks
#                  or ~/.jdks). Oracle's JDK cannot run the screen tests.
#   GRADLE_BIN     Gradle 9.7.1 or newer (default: one that is already in
#                  ~/.gradle; without one the wrapper downloads it)
#   WORK_DIR       where the copies go (default: /tmp/droidpod-windows)
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
WORK="${WORK_DIR:-/tmp/droidpod-windows}"
SIGNING="${SIGNING_DIR:-$ROOT/signing}"

die() {
  echo "ERROR: $*" >&2
  exit 1
}

case "$(uname -s)" in MINGW*|MSYS*) ;; *) die "This is for Git Bash on Windows. Use android-app/build.sh." ;; esac

# ---- Tools ---------------------------------------------------------------------
REAL_SDK="$(cygpath -u "${ANDROID_HOME:-$LOCALAPPDATA/Android/Sdk}")"
find_jdk() {
  local javac major
  for javac in "$ROOT"/.jdk/*/bin/javac.exe "$HOME"/.gradle/jdks/*/bin/javac.exe "$HOME"/.gradle/jdks/*/*/bin/javac.exe "$HOME"/.jdks/*/bin/javac.exe; do
    [ -x "$javac" ] || continue
    major="$("$javac" -version 2>&1 | sed -n 's/^javac \([0-9]*\).*/\1/p')"
    if [ "${major:-0}" -ge 25 ]; then dirname "$(dirname "$javac")"; return; fi
  done
}
JDK="${TEST_JDK:-$(find_jdk)}"
[ -n "$JDK" ] || die "No OpenJDK 25 or newer found. Set TEST_JDK."
JDK="$(cygpath -u "$JDK")"
[ -x "$JDK/bin/javac.exe" ] || die "$JDK has no bin/javac.exe."
if [ -z "${GRADLE_BIN:-}" ]; then
  # The oldest that is new enough is the closest to what upstream uses.
  GRADLE_BIN="$(for g in "$HOME"/.gradle/wrapper/dists/gradle-*/*/gradle-*/bin/gradle; do
    v="${g%/bin/gradle}"; v="${v##*/gradle-}"
    [ "$(printf '%s\n' 9.7.1 "$v" | sort -V | head -n 1)" != 9.7.1 ] || echo "$v $g"
  done | sort -V | head -n 1 | cut -d' ' -f2-)"
fi
if [ -n "$GRADLE_BIN" ]; then export GRADLE_BIN; else unset GRADLE_BIN; fi
BT="$(ls "$REAL_SDK/build-tools" 2>/dev/null | grep -E '^36(\.[0-9]+)*$' | sort -V | tail -n 1)" || true
[ -n "$BT" ] || die "No build-tools 36 in $REAL_SDK."
[ -f "$REAL_SDK/platforms/android-36/android.jar" ] || die "No platform android-36 in $REAL_SDK."
command -v go >/dev/null || die "go not found."
command -v python >/dev/null || die "python not found."

tool() { cat > "$1"; chmod +x "$1"; }

make_tools() {
  local bin="$WORK/bin" sdk="$WORK/sdk" part t
  mkdir -p "$bin"
  # A copy of the SDK's parts that are needed, because sign.sh calls apksigner
  # without the .bat that it has on Windows.
  for part in "build-tools/$BT" platforms/android-36 licenses; do
    [ -d "$REAL_SDK/$part" ] && [ ! -f "$sdk/$part/.copied" ] || continue
    mkdir -p "$sdk/$part"
    cp -r "$REAL_SDK/$part/." "$sdk/$part/"
    touch "$sdk/$part/.copied"
  done
  tool "$sdk/build-tools/$BT/apksigner" <<E
#!/usr/bin/env bash
args=()
for a in "\$@"; do
  case "\$a" in -J*) args+=("-\${a#-J}") ;; *) break ;; esac
  shift
done
exec "$JDK/bin/java.exe" \${args[@]+"\${args[@]}"} -cp "$(cygpath -m "$REAL_SDK/build-tools/$BT/lib/apksigner.jar")" com.android.apksigner.ApkSignerTool "\$@"
E

  # For test.sh: Java cannot read the Git Bash paths in a class path.
  for t in java javac; do
    tool "$bin/$t" <<E
#!/usr/bin/env bash
args=() prev=
for a in "\$@"; do
  case "\$prev" in -classpath|-cp) a="\$(cygpath -wp "\$a")" ;; esac
  args+=("\$a") prev="\$a"
done
exec "$JDK/bin/$t.exe" "\${args[@]}"
E
  done
}

# ---- Copies with LF line endings ---------------------------------------------------
# $1: folder, $2: a tag, or empty for the working tree with uncommitted changes.
copy() {
  local dir="${WORK:?}/${1:?}" tree="$2" index
  cd "$ROOT"
  if [ -z "$tree" ]; then
    index="$WORK/index"
    cp "$(git rev-parse --git-path index)" "$index"
    GIT_INDEX_FILE="$index" git add -A 2>/dev/null
    tree="$(GIT_INDEX_FILE="$index" git write-tree)"
  fi
  rm -rf "$dir"
  mkdir -p "$dir"
  git -c core.autocrlf=false archive "$tree" | tar -x -C "$dir"
}

use_tools() {
  unset JAVA_HOME ANDROID_SDK_ROOT
  export PATH="$WORK/bin:$PATH" ANDROID_HOME="$WORK/sdk"
}

# ---- Commands ------------------------------------------------------------------------
build() {
  copy app ""
  use_tools
  cd "$WORK/app/tsfunnel"
  echo "Building tsfunnel..."
  CGO_ENABLED=0 GOOS=android GOARCH=arm64 go build -ldflags="-s -w" -o libtsfunnel.so .
  JAVA_HOME="$JDK" SIGNING_DIR="$SIGNING" bash "$WORK/app/scripts/build-signed.sh"
  python "$WORK/app/scripts/check-apk.py" "$WORK/app/android-app/build/droidpod.apk" arm64-v8a
  mkdir -p "$ROOT/android-app/build"
  cp "$WORK/app/android-app/build/droidpod.apk" "$ROOT/android-app/build/droidpod.apk"
  echo "Copied to $ROOT/android-app/build/droidpod.apk"
}

# Runs every test in copy $1 and writes the names of those that fail to $1.failed.
run_tests() {
  local dir="$WORK/$1" log="$WORK/$1.log"
  cd "$dir"
  : > "$log"
  echo "[$1] Go tests..."
  (cd tsfunnel && go vet ./... && go test ./...) >> "$log" 2>&1 || true
  echo "[$1] JVM tests..."
  if [ -f android-app/cloudflare/test.sh ]; then
    bash android-app/cloudflare/test.sh >> "$log" 2>&1 || echo "--- FAIL: cloudflare/test.sh " >> "$log"
  fi
  bash android-app/test.sh >> "$log" 2>&1 || echo "--- FAIL: android-app/test.sh " >> "$log"
  # One run at a time: the tests use fixed ports.
  echo "[$1] Screen tests (a few minutes)..."
  JAVA_HOME="$JDK" bash android-app/test-robolectric.sh >> "$log" 2>&1 || true
  grep -aqE '^(OK|FAILED) \([0-9]+ tests' "$log" || echo "--- FAIL: test-robolectric.sh did not run " >> "$log"
  { sed -nE 's/^ *--- FAIL: ([^ ]+).*/\1/p' "$log"
    tr -d '\r' < "$log" | sed -nE 's/^(.*\.)?([A-Za-z0-9_]+) > (.+) FAILED$/\2.\3/p'
    grep -aE '^(FAIL.*\[(build|setup) failed\]|vet: )' "$log" || true; } | sort -u > "$WORK/$1.failed"
  echo "[$1] $(wc -l < "$WORK/$1.failed") failed, log: $log"
}

run_all() {
  copy app ""
  if [ -n "${1:-}" ]; then copy upstream "$1"; fi
  use_tools
  run_tests app
  if [ -z "${1:-}" ]; then
    cat "$WORK/app.failed"
    return
  fi
  run_tests upstream
  echo
  echo "Fails here and in $1:"
  comm -12 "$WORK/app.failed" "$WORK/upstream.failed" | sed 's/^/  /'
  echo "Fails only here:"
  comm -23 "$WORK/app.failed" "$WORK/upstream.failed" | sed 's/^/  /'
}

mkdir -p "$WORK"
make_tools
case "${1:-}" in
  build) build ;;
  test) run_all "${2:-}" ;;
  *) die "usage: scripts/windows.sh build | test [upstream tag]" ;;
esac
