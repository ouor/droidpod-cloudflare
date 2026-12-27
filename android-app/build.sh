#!/usr/bin/env bash
# Builds android-app/build/droidpod.apk: Gradle (build.gradle) compiles and
# packages the app with the managed browser's engine, and sign.sh signs it.
#
# Environment (all optional):
#   ANDROID_HOME / ANDROID_SDK_ROOT   Android SDK location
#   JAVA_HOME                         JDK 25 or newer; one is looked for if it
#                                     is unset or names an older JDK
#   GRADLE_BIN                        Gradle 9.7.1 or newer; without it the
#                                     wrapper (gradlew) downloads that version
#   TARGET_ABI                        arm64-v8a (default), armeabi-v7a or x86_64;
#                                     must match the libtsfunnel.so build
#   SIGN=no                           leave the APK unsigned, in
#                                     build/outputs/apk/release, to be signed
#                                     where no build can see the key (release.yml)
#   KEYSTORE_PATH, KEYSTORE_PASS,     the release signing key; see sign.sh
#   KEY_ALIAS, KEY_PASS
set -euo pipefail

DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$DIR/.." && pwd)"
BUILD="$DIR/build"
APK="$BUILD/droidpod.apk"
SIGN="${SIGN:-yes}"

# shellcheck source=android-app/gradle-env.sh
. "$DIR/gradle-env.sh"
[ -x "$BUILD_TOOLS/aapt2" ] || die "$BUILD_TOOLS/aapt2 is missing."

# ---- What to build -----------------------------------------------------------
export TARGET_ABI="${TARGET_ABI:-arm64-v8a}"
case "$TARGET_ABI" in
  arm64-v8a|armeabi-v7a|x86_64) ;;
  *) die "TARGET_ABI must be arm64-v8a, armeabi-v7a or x86_64 (got: $TARGET_ABI)." ;;
esac

TSBIN="$ROOT/tsfunnel/libtsfunnel.so"
[ -f "$TSBIN" ] || die "$TSBIN not found. Build it first:
  arm64-v8a:   (cd tsfunnel && CGO_ENABLED=0 GOOS=android GOARCH=arm64 go build -ldflags=\"-s -w\" -o libtsfunnel.so .)
  armeabi-v7a: (cd tsfunnel && CGO_ENABLED=1 GOOS=android GOARCH=arm GOARM=7 CC=<ndk>/toolchains/llvm/prebuilt/<host>/bin/armv7a-linux-androideabi28-clang go build -ldflags=\"-s -w\" -o libtsfunnel.so .)
  x86_64:      (cd tsfunnel && CGO_ENABLED=1 GOOS=android GOARCH=amd64 CC=<ndk>/toolchains/llvm/prebuilt/<host>/bin/x86_64-linux-android28-clang go build -ldflags=\"-s -w\" -o libtsfunnel.so .)
  then re-run this script with TARGET_ABI=$TARGET_ABI"

# Before the build, which takes a while.
if [ "$SIGN" != no ]; then "$DIR/sign.sh" --check; fi

# ---- Build ---------------------------------------------------------------------
# A failed build leaves no APK of an earlier one behind.
UNSIGNED="$BUILD/outputs/apk/release/droidpod-release-unsigned.apk"
rm -f "$APK" "$APK.idsig" "$UNSIGNED"
echo "[1/2] gradle..."
# tsfunnelLibrary comes first: it checks that libtsfunnel.so is for TARGET_ABI.
run_gradle tsfunnelLibrary assembleRelease || die "The Gradle build failed; the reason is above."
[ -f "$UNSIGNED" ] || die "Gradle did not write $UNSIGNED."

# ---- Sign ----------------------------------------------------------------------
if [ "$SIGN" = no ]; then
  echo "Built $UNSIGNED ($TARGET_ABI, not signed)"
  exit 0
fi
echo "[2/2] sign..."
"$DIR/sign.sh" "$UNSIGNED" "$APK"
echo "Built $APK ($TARGET_ABI)"
