# shellcheck shell=bash
# Finds what the Gradle build needs. Sourced by build.sh, sign.sh and
# test-robolectric.sh, which describe the variables it reads; sets
#   JAVA_HOME      a JDK 25 or newer
#   ANDROID_HOME   the Android SDK
#   BUILD_TOOLS    the folder of its build tools
# and defines run_gradle, die and warn.

GRADLE_ENV_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# A JDK, a Gradle, an SDK and the engine's files that a development Mac may
# already have; nothing depends on it.
LAB="${DROIDPOD_LAB_CACHE:-$HOME/Library/Caches/droidpod-cef-lab}"

die() {
  echo "ERROR: $*" >&2
  exit 1
}

warn() {
  echo "NOTE: $*" >&2
}

# ---- JDK ---------------------------------------------------------------------
# The browser engine's classes are compiled for Java 25, so the compiler has to
# be able to read those. DroidPod's own code stays at Java 17.
java_major() {
  [ -n "$1" ] && [ -x "$1/bin/javac" ] || return 0
  "$1/bin/javac" -version 2>&1 | sed -n 's/^javac \([0-9]*\).*/\1/p' | head -n 1
}

find_jdk() {
  local candidate major path_jdk=""
  if command -v javac >/dev/null 2>&1; then
    path_jdk="$(javac -J-XshowSettings:properties -version 2>&1 | sed -n 's/^ *java\.home = //p' | head -n 1)"
  fi
  for candidate in \
    "${JAVA_HOME:-}" \
    "${JAVA_HOME_25_X64:-}" \
    "${JAVA_HOME_25_ARM64:-}" \
    /opt/homebrew/opt/openjdk@25/libexec/openjdk.jdk/Contents/Home \
    /usr/local/opt/openjdk@25/libexec/openjdk.jdk/Contents/Home \
    "$([ -x /usr/libexec/java_home ] && /usr/libexec/java_home -v 25 2>/dev/null || true)" \
    "$LAB/jdk/Contents/Home" \
    "$path_jdk"; do
    major="$(java_major "$candidate")"
    if [ -n "$major" ] && [ "$major" -ge 25 ]; then
      echo "$candidate"
      return 0
    fi
  done
}

FOUND_JDK="$(find_jdk)"
[ -n "$FOUND_JDK" ] || die "No JDK 25 or newer found; the browser engine's classes need it. Install one (brew install openjdk@25, or Temurin 25) and set JAVA_HOME."
if [ -n "${JAVA_HOME:-}" ] && [ "$FOUND_JDK" != "$JAVA_HOME" ]; then
  warn "JAVA_HOME=$JAVA_HOME is older than JDK 25; using $FOUND_JDK."
fi
export JAVA_HOME="$FOUND_JDK"
export PATH="$JAVA_HOME/bin:$PATH"

# ---- Android SDK -------------------------------------------------------------
# Prints the highest "<major>[.x.y]" directory name in $1 whose major version
# is at least $3, preferring major version $2 when it is installed.
pick_version() {
  local dir="$1" preferred="$2" minimum="$3" strip="${4:-}"
  [ -d "$dir" ] || return 0
  local all
  all="$(ls -1 "$dir" | sed "s/^$strip//" | grep -E '^[0-9]+(\.[0-9]+)*$' | sort -t. -k1,1n -k2,2n -k3,3n || true)"
  local best
  best="$(echo "$all" | awk -F. -v p="$preferred" '$1 == p' | tail -n 1)"
  if [ -z "$best" ]; then
    best="$(echo "$all" | awk -F. -v m="$minimum" '$1 >= m' | tail -n 1)"
  fi
  [ -n "$best" ] && echo "$strip$best"
  return 0
}

SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [ -z "$SDK" ]; then
  case "$(uname -s)" in
    Darwin) SDK="$HOME/Library/Android/sdk" ;;
    *) SDK="$HOME/Android/Sdk" ;;
  esac
  if [ -z "$(pick_version "$SDK/platforms" 36 36 android-)" ] && [ -d "$LAB/sdk/platforms" ]; then
    SDK="$LAB/sdk"
  fi
fi
[ -d "$SDK" ] || die "Android SDK not found at $SDK. Set ANDROID_HOME."

BT_VERSION="$(pick_version "$SDK/build-tools" 36 36)"
[ -n "$BT_VERSION" ] || die "No build-tools 36 or newer in $SDK/build-tools. Install one: sdkmanager \"build-tools;36.0.0\""
BUILD_TOOLS="$SDK/build-tools/$BT_VERSION"

PLATFORM="$(pick_version "$SDK/platforms" 36 36 android-)"
[ -n "$PLATFORM" ] || die "No platform android-36 or newer in $SDK/platforms. Install one: sdkmanager \"platforms;android-36\""
COMPILE_SDK="${PLATFORM#android-}"
COMPILE_SDK="${COMPILE_SDK%%.*}"

export ANDROID_HOME="$SDK"
# Gradle refuses two variables that name different folders.
unset ANDROID_SDK_ROOT

# ---- Gradle ------------------------------------------------------------------
if [ -n "${GRADLE_BIN:-}" ]; then
  [ -x "$GRADLE_BIN" ] || command -v "$GRADLE_BIN" >/dev/null 2>&1 || die "GRADLE_BIN=$GRADLE_BIN cannot be run."
elif [ -x "$LAB/gradle-9.7.1/bin/gradle" ]; then
  GRADLE_BIN="$LAB/gradle-9.7.1/bin/gradle"
else
  # Downloads the version that gradle/wrapper names, once, and checks its hash.
  GRADLE_BIN="$GRADLE_ENV_DIR/gradlew"
fi

# Runs Gradle in this folder. The engine's files come from its own server,
# unless this is a development build and a copy is at hand; an APK that is left
# unsigned (SIGN=no) may be signed with the release key later. That key and
# its passwords are not passed on, under none of the names that sign.sh and the
# repository's secrets have for them: Gradle runs other people's plugins.
run_gradle() {
  local mirror=()
  if [ -z "${KEYSTORE_PATH:-}" ] && [ "${SIGN:-yes}" != no ] && [ -d "$LAB/repo/com/cefrium" ]; then
    mirror=("-PcefriumMirror=$LAB/repo")
  fi
  env -u KEYSTORE_PATH -u KEYSTORE_PASS -u KEY_ALIAS -u KEY_PASS \
    -u ANDROID_KEYSTORE_B64 -u ANDROID_KEYSTORE_PASSWORD -u ANDROID_KEY_ALIAS -u ANDROID_KEY_PASSWORD \
    "$GRADLE_BIN" --project-dir "$GRADLE_ENV_DIR" --no-daemon --console=plain --quiet \
    "-PcompileSdk=$COMPILE_SDK" "-PbuildTools=$BT_VERSION" \
    ${mirror[@]+"${mirror[@]}"} "$@"
}

echo "Using JDK $(java_major "$JAVA_HOME"), build-tools $BT_VERSION, platform $PLATFORM, $GRADLE_BIN"
