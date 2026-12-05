#!/bin/sh
# The real LinkClient against the real Kotlin LinkServer (android/link/harness.sh), in separate processes on this Mac.
# Needs JDK 17 and the Android build. Usage: scripts/interop.sh [times]
# SIMBRIDGE_HARNESS=<path of harness.sh> and HARNESS_SKIP_BUILD=1 (use what was built last) are optional.
cd "$(dirname "$0")/.." || exit 1
: "${JAVA_HOME:=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home}"
export JAVA_HOME
harness="${SIMBRIDGE_HARNESS:-../../android/link/harness.sh}"
if [ -z "$HARNESS_SKIP_BUILD" ]; then
    (cd "$(dirname "$harness")/.." && ./gradlew -q :link:harnessClasspath </dev/null) || exit 1
fi
export SIMBRIDGE_INTEROP=1
swift build --build-tests || exit 1
i=0
while [ "$i" -lt "${1:-1}" ]; do
    i=$((i + 1))
    swift test --skip-build --filter ${FILTER:-InteropTests} || exit 1
done
