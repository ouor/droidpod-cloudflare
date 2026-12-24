#!/usr/bin/env bash
# Builds the APK with the owner's key (signing/SIGNING.md) and checks that the
# certificate is the one in signing/release.crt.
#
# SIGNING_DIR   where release.p12 and keystore.properties are (default: signing/)
# The other variables are those of android-app/build.sh.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SIGNING_DIR="${SIGNING_DIR:-$ROOT/signing}"
APK="$ROOT/android-app/build/droidpod.apk"

for f in release.p12 keystore.properties; do
  [ -f "$SIGNING_DIR/$f" ] || { echo "ERROR: $SIGNING_DIR/$f is missing. Ask the owner for it; do not make a new key." >&2; exit 1; }
done

export KEYSTORE_PATH="$SIGNING_DIR/release.p12"
export KEY_ALIAS=release
KEYSTORE_PASS="$(sed -n 's/^storePassword=//p' "$SIGNING_DIR/keystore.properties" | tr -d '\r')"
export KEYSTORE_PASS
export KEY_PASS="$KEYSTORE_PASS"
bash "$ROOT/android-app/build.sh"

SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}"
SIGNER="$(ls -d "$SDK"/build-tools/*/apksigner | sort -V | tail -n 1)"
want="$(sed '/-----/d' "$ROOT/signing/release.crt" | tr -d '\r\n' | base64 -d | sha256sum | cut -d' ' -f1)"
got="$("$SIGNER" verify --print-certs "$APK" | sed -n 's/.*certificate SHA-256 digest: *//p' | tr -d '\r')"
if [ "$got" != "$want" ]; then
  rm -f "$APK"
  echo "ERROR: signed with $got instead of $want. The APK was deleted." >&2
  exit 1
fi
echo "Certificate SHA-256: $got"
