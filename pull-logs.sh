#!/usr/bin/env bash
# Pull the recorded CSV/event logs off the watch.
set -euo pipefail

WATCH="${WATCH:?set WATCH=<watch-ip>:5555}"
PKG=com.rubfer.rumbo
DEST="$(dirname "$0")/logs"

mkdir -p "$DEST"
adb connect "$WATCH" >/dev/null
adb -s "$WATCH" pull "/sdcard/Android/data/$PKG/files/." "$DEST"
echo ">> pulled to $DEST"
ls -lh "$DEST"
