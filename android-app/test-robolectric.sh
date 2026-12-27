#!/usr/bin/env bash
# Runs the tests of the app code that needs the Android framework (the
# activity and the services) on a plain JVM under Robolectric: no emulator,
# no device. android-app/test.sh covers the code that needs no framework.
#
# Needs what build.sh needs, but no libtsfunnel.so: they are the unit tests of
# the Gradle build. The first run also downloads the test libraries listed in
# test-robolectric/pom.xml and the Android framework jar Robolectric runs on.
# Nothing here goes into the APK.
#
# Usage: test-robolectric.sh [test class or pattern ...]
#
# Environment (all optional):
#   ANDROID_HOME / ANDROID_SDK_ROOT   Android SDK location
#   JAVA_HOME                         JDK 25 or newer; one is looked for if it
#                                     is unset or names an older JDK
#   GRADLE_BIN                        Gradle 9.7.1 or newer; without it the
#                                     wrapper (gradlew) downloads that version
#   GOLDEN_UPDATE=1                   record what the app does now as the
#                                     expected output (test-robolectric/golden)
set -euo pipefail

DIR="$(cd "$(dirname "$0")" && pwd)"
# shellcheck source=android-app/gradle-env.sh
. "$DIR/gradle-env.sh"

FILTER=()
for name in "$@"; do
  FILTER+=(--tests "$name")
done

echo "Running the tests..."
run_gradle testReleaseUnitTest ${FILTER[@]+"${FILTER[@]}"} \
  || die "Tests failed; the reasons are above and in $DIR/build/reports/tests/testReleaseUnitTest/index.html"
