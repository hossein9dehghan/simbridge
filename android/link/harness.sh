#!/bin/sh
# The phone's side of the link on this Mac, over TCP, with invented messages and throwaway keys.
# See LinkHarness.kt. Example: ./harness.sh --echo --auto-pair
# HARNESS_SKIP_BUILD=1 starts what was built last, without Gradle.
cd "$(dirname "$0")/.." || exit 1
: "${JAVA_HOME:=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home}"
export JAVA_HOME
classpath=link/build/harness.classpath
if [ -z "$HARNESS_SKIP_BUILD" ] || [ ! -f "$classpath" ]; then
    ./gradlew -q :link:harnessClasspath </dev/null 1>&2 || exit 1
fi
exec "$JAVA_HOME/bin/java" -Xmx128m -Djava.library.path=link/build/opus-host -cp "$(cat "$classpath")" dev.simbridge.link.harness.LinkHarnessKt "$@"
