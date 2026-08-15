#!/usr/bin/env bash
# Build, install on the watch, launch, and stream the GNSS log.
set -euo pipefail

WATCH="${WATCH:?set WATCH=<watch-ip>:5555}"
PKG=com.rubfer.rumbo
cd "$(dirname "$0")"

export ANDROID_SDK_ROOT="${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}"

echo ">> connecting to $WATCH"
adb connect "$WATCH" >/dev/null
adb -s "$WATCH" wait-for-device

echo ">> building"
./gradlew --console=plain :app:assembleDebug

echo ">> installing"
adb -s "$WATCH" install -r -g app/build/outputs/apk/debug/app-debug.apk

echo ">> launching"
adb -s "$WATCH" shell am start -n "$PKG/.MainActivity"

echo ">> streaming log (ctrl-c to stop)"
adb -s "$WATCH" logcat -c
adb -s "$WATCH" logcat -s GNSS:I
