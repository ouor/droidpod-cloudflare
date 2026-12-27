#!/usr/bin/env bash
# Signs an APK. A step of its own, so that the release key never is where Gradle
# runs, which executes other people's plugins: build.sh calls it when Gradle is
# done, and release.yml calls it in a step that alone has the key.
#
# Usage: sign.sh <unsigned.apk> <signed.apk>
#        sign.sh --check      only looks whether it has all it needs
#
# Environment (all optional):
#   KEYSTORE_PATH, KEYSTORE_PASS,     release signing key; without KEYSTORE_PATH
#   KEY_ALIAS, KEY_PASS               the APK is signed with a local debug key
#   ANDROID_HOME, JAVA_HOME           as for build.sh
set -euo pipefail

DIR="$(cd "$(dirname "$0")" && pwd)"
# Updater.java refuses anything larger, so a phone could never update to it.
MAX_APK_BYTES=$((300 * 1024 * 1024))

# shellcheck source=android-app/gradle-env.sh
. "$DIR/gradle-env.sh" >/dev/null
[ -x "$BUILD_TOOLS/apksigner" ] || die "$BUILD_TOOLS/apksigner is missing."
if [ -n "${KEYSTORE_PATH:-}" ]; then
  [ -f "$KEYSTORE_PATH" ] || die "KEYSTORE_PATH=$KEYSTORE_PATH does not exist."
  [ -n "${KEYSTORE_PASS:-}" ] || die "KEYSTORE_PASS is required with KEYSTORE_PATH."
  [ -n "${KEY_ALIAS:-}" ] || die "KEY_ALIAS is required with KEYSTORE_PATH."
fi
if [ "${1:-}" = --check ]; then exit 0; fi
[ $# -eq 2 ] || die "Usage: sign.sh <unsigned.apk> <signed.apk>"
IN="$1"
OUT="$2"
[ -f "$IN" ] || die "$IN does not exist."

if [ -n "${KEYSTORE_PATH:-}" ]; then
  export KEYSTORE_PASS
  export KEY_PASS="${KEY_PASS:-$KEYSTORE_PASS}"
  SIGNED_WITH="release key \"$KEY_ALIAS\""
  KEYSTORE="$KEYSTORE_PATH"
else
  # A debug key that exists only on this machine. An APK signed with it can
  # only be updated by APKs built here, so keep the file around.
  KEYSTORE="$DIR/debug.keystore"
  export KEYSTORE_PASS=android
  export KEY_PASS=android
  KEY_ALIAS=debug
  if [ ! -f "$KEYSTORE" ]; then
    keytool -genkeypair -keystore "$KEYSTORE" -storepass android -alias debug \
      -keypass android -keyalg RSA -keysize 2048 -validity 10000 \
      -dname "CN=DroidPod Debug,O=DroidPod,C=US" >/dev/null 2>&1 \
      || die "Could not create $KEYSTORE."
  fi
  SIGNED_WITH="local debug key"
fi

# apksigner loads a native library, which JDK 25 warns about unless told it may.
apksigner() {
  "$BUILD_TOOLS/apksigner" -J-enable-native-access=ALL-UNNAMED "$@"
}
rm -f "$OUT" "$OUT.idsig"
# Passwords travel through the environment, not the command line, so they do
# not show up in process listings or CI logs.
apksigner sign --ks "$KEYSTORE" --ks-key-alias "$KEY_ALIAS" \
  --ks-pass env:KEYSTORE_PASS --key-pass env:KEY_PASS \
  --out "$OUT" "$IN"
apksigner verify "$OUT"

SIZE="$(wc -c < "$OUT" | tr -d '[:space:]')"
if [ "$SIZE" -gt "$MAX_APK_BYTES" ]; then
  mv "$OUT" "${OUT%.apk}-too-large.apk"
  die "The APK has $SIZE bytes; DroidPod's updater refuses more than $MAX_APK_BYTES."
fi
echo "Signed $OUT ($SIZE bytes) with the $SIGNED_WITH"
