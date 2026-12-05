#!/usr/bin/env bash
# Phase 0 call-audio probe: build/install the APK, run the shell-UID probe, pull results.
#
#   scripts/phase0.sh [info|capture|inject|blind|all] [seconds]
#
# Needs one Android device visible to `adb devices` (USB or `adb pair`/`adb connect`).
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
PKG="dev.simbridge"
MAIN="dev.simbridge.shell.ShellMain"
MODE="${1:-all}"
SECONDS_PER_SOURCE="${2:-5}"
APK="$ROOT/android/app/build/outputs/apk/debug/app-debug.apk"

: "${ANDROID_HOME:=$HOME/Library/Android/sdk}"
BREW_JDK17=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
[[ -z "${JAVA_HOME:-}" && -d "$BREW_JDK17" ]] && export JAVA_HOME="$BREW_JDK17"
export PATH="$ANDROID_HOME/platform-tools:$PATH"

command -v adb >/dev/null || { echo "adb not found (Android SDK platform-tools)"; exit 1; }
[[ "$(adb get-state 2>/dev/null)" == device ]] || { echo "no Android device in 'adb devices'"; exit 1; }

if [[ "${SKIP_BUILD:-0}" != 1 ]]; then
  (cd "$ROOT/android" && ./gradlew -q :app:assembleDebug)
fi
adb install -r -t "$APK" >/dev/null
echo "installed $PKG"

APK_ON_DEVICE="$(adb shell pm path "$PKG" | head -1 | tr -d '\r' | sed 's/^package://')"
MODEL="$(adb shell getprop ro.product.model | tr -d '\r' | tr ' ' '_')"

latest() { adb shell 'ls -1d /data/local/tmp/simbridge/*/ 2>/dev/null | tail -1' | tr -d '\r'; }
BEFORE="$(latest)"

# -t gives the probe a TTY so it can ask y/n questions during the inject step.
adb shell -t "CLASSPATH=$APK_ON_DEVICE app_process / $MAIN $MODE $SECONDS_PER_SOURCE" || true

LATEST="$(latest)"
if [[ -n "$LATEST" && "$LATEST" != "$BEFORE" ]]; then
  DEST="$ROOT/docs/device-results/${MODEL}-$(basename "$LATEST")"
  mkdir -p "$DEST"
  adb pull "$LATEST." "$DEST" >/dev/null
  echo "results: $DEST"
else
  echo "no new results"
fi
