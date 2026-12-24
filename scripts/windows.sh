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
#   TEST_JDK       OpenJDK 17 or newer (default: the newest one Gradle has
#                  downloaded). Oracle's JDK cannot run the screen tests.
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
JDK="${TEST_JDK:-$(ls -d "$HOME"/.gradle/jdks/*/bin/javac.exe 2>/dev/null | sort -V | tail -n 1 | sed 's#/bin/javac.exe$##')}"
[ -n "$JDK" ] || die "No OpenJDK found. Set TEST_JDK."
JDK="$(cygpath -u "$JDK")"
[ -x "$JDK/bin/javac.exe" ] || die "$JDK has no bin/javac.exe."
BT="$(ls "$REAL_SDK/build-tools" 2>/dev/null | grep -E '^36(\.[0-9]+)*$' | sort -V | tail -n 1)" || true
[ -n "$BT" ] || die "No build-tools 36 in $REAL_SDK."
[ -f "$REAL_SDK/platforms/android-36/android.jar" ] || die "No platform android-36 in $REAL_SDK."
command -v go >/dev/null || die "go not found."
command -v python >/dev/null || die "python not found."

tool() { cat > "$1"; chmod +x "$1"; }

make_tools() {
  local bin="$WORK/bin" sdk="$WORK/sdk" real="$REAL_SDK/build-tools/$BT"
  mkdir -p "$bin" "$sdk/build-tools/$BT" "$sdk/platforms/android-36" "$WORK/libs"
  cmp -s "$REAL_SDK/platforms/android-36/android.jar" "$sdk/platforms/android-36/android.jar" \
    || cp "$REAL_SDK/platforms/android-36/android.jar" "$sdk/platforms/android-36/"

  # Class paths and argument files hold Git Bash paths, which Java cannot read.
  local t
  for t in java javac; do
    tool "$bin/$t" <<E
#!/usr/bin/env bash
conf="\$(printf '%s\n' "\$@" | sed -n 's#^\([^:]*/robolectric/config\):.*#\1#p' | head -n 1)"
if [ -n "\$conf" ]; then
  f="\$conf/com/android/tools/test_config.properties"
  while IFS='=' read -r k v; do
    case "\$v" in /*) v="\$(cygpath -m "\$v")" ;; esac
    echo "\$k=\$v"
  done < "\$f" > "\$f.new"
  mv "\$f.new" "\$f"
fi
args=() prev=
for a in "\$@"; do
  case "\$a" in @*) f="\${a#@}"; cygpath -m -f "\$f" > "\$f.win"; a="@\$(cygpath -m "\$f.win")" ;; esac
  case "\$prev" in -classpath|-cp) a="\$(cygpath -wp "\$a")" ;; esac
  args+=("\$a") prev="\$a"
done
exec "$JDK/bin/$t.exe" "\${args[@]}"
E
  done
  tool "$bin/keytool" <<E
#!/usr/bin/env bash
exec "$JDK/bin/keytool.exe" "\$@"
E
  tool "$bin/zip" <<'E'
#!/usr/bin/env python
"""zip -q -u [-0] archive file... : the only form build.sh uses."""
import sys, zipfile
names = [a for a in sys.argv[1:] if a not in ("-q", "-u", "-0")]
how = zipfile.ZIP_STORED if "-0" in sys.argv else zipfile.ZIP_DEFLATED
with zipfile.ZipFile(names[0], "a", how) as z:
    for name in names[1:]:
        z.write(name, name)
E
  for t in aapt2 zipalign; do
    tool "$sdk/build-tools/$BT/$t" <<E
#!/usr/bin/env bash
exec "$real/$t.exe" "\$@"
E
  done
  tool "$sdk/build-tools/$BT/apksigner" <<E
#!/usr/bin/env bash
exec java -cp "$real/lib/apksigner.jar" com.android.apksigner.ApkSignerTool "\$@"
E
  # Its arguments, one per class, are too long for a Windows command line.
  tool "$sdk/build-tools/$BT/d8" <<E
#!/usr/bin/env bash
printf '%s\n' "\$@" > "$WORK/d8.args"
exec java -cp "$real/lib/d8.jar" com.android.tools.r8.D8 "@$WORK/d8.args"
E

  # Maven only downloads the libraries in test-robolectric/pom.xml. Without
  # it, a Gradle that is already on this PC does the same.
  if ! command -v mvn >/dev/null; then
    local gradle
    gradle="$(ls -d "$HOME"/.gradle/wrapper/dists/gradle-*/*/gradle-*/bin/gradle 2>/dev/null | sort -V | tail -n 1)"
    echo "rootProject.name = 'libs'" > "$WORK/libs/settings.gradle"
    tool "$bin/mvn" <<E
#!/usr/bin/env bash
[ -n "$gradle" ] || { echo "Neither mvn nor a Gradle was found." >&2; exit 1; }
while [ \$# -gt 0 ]; do
  case "\$1" in -f) pom="\$2"; shift ;; -DoutputDirectory=*) out="\${1#*=}" ;; esac
  shift
done
python - "\$(cygpath -m "\$pom")" > "$WORK/libs/build.gradle" <<'P'
import sys, xml.etree.ElementTree as ET
ns = {"m": "http://maven.apache.org/POM/4.0.0"}
print("plugins { id 'base' }\nrepositories {")
for repo in ("mavenCentral", "google"):
    print("  %s { metadataSources { mavenPom(); artifact(); ignoreGradleMetadataRedirection() } }" % repo)
print("}\nconfigurations { t }\ndependencies {")
for d in ET.parse(sys.argv[1]).getroot().findall("m:dependencies/m:dependency", ns):
    print("  t '%s'" % ":".join(d.find("m:" + k, ns).text for k in ("groupId", "artifactId", "version")))
print("}\ntasks.register('cp', Copy) { from configurations.t; into project.property('out') }")
P
exec "$gradle" -q -p "\$(cygpath -m "$WORK/libs")" cp "-Pout=\$(cygpath -m "\$out")"
E
  fi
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
  # Keeps the test libraries, which take a while to download.
  if [ -d "$dir/android-app/build/robolectric/lib" ]; then
    mkdir -p "$WORK/keep"
    mv "$dir/android-app/build/robolectric/lib" "$WORK/keep/lib"
  fi
  rm -rf "$dir"
  mkdir -p "$dir/android-app/build/robolectric"
  git -c core.autocrlf=false archive "$tree" | tar -x -C "$dir"
  if [ -d "$WORK/keep/lib" ]; then mv "$WORK/keep/lib" "$dir/android-app/build/robolectric/lib"; fi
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
  SIGNING_DIR="$SIGNING" bash "$WORK/app/scripts/build-signed.sh"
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
  bash android-app/test-robolectric.sh >> "$log" 2>&1 || true
  grep -aqE '^(OK \(|Tests run:)' "$log" || echo "--- FAIL: test-robolectric.sh did not run " >> "$log"
  { sed -nE 's/^ *--- FAIL: ([^ ]+).*/\1/p' "$log"
    sed -nE 's/^[0-9]+\) ([A-Za-z0-9_]+)\((.*\.)?([A-Za-z0-9_]+)\).*/\3.\1/p' "$log"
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
