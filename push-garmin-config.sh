#!/usr/bin/env bash
# One-time Garmin Connect setup for the watch.
#
# Logs in on the PC (where MFA and Garmin's bot protection are survivable), then copies the
# resulting OAuth2 tokens to the watch. After this the watch uploads runs by itself: it only
# ever needs to refresh the bearer token and POST the file.
#
#   ./push-garmin-config.sh [adb-host:port]
set -euo pipefail
cd "$(dirname "$0")"

WATCH="${1:?usage: ./push-garmin-config.sh <watch-ip>:5555}"
PKG=com.rubfer.rumbo
TOKENS="$HOME/.config/gnss-diag/garmin-tokens"

if [ ! -x .venv-garmin/bin/python ]; then
  echo "setting up the Garmin virtualenv…"
  python3 -m venv .venv-garmin
  ./.venv-garmin/bin/pip install -q --upgrade pip
  ./.venv-garmin/bin/pip install -q garminconnect
fi

echo "== logging in to Garmin Connect =="
# Run the script as a FILE, never piped on stdin: `python - <<EOF` makes stdin the program
# text, so input() gets EOF and the login fails before prompting.
./.venv-garmin/bin/python garmin_setup.py "$TOKENS" garmin-watch.json

echo "== copying to the watch =="
adb connect "$WATCH" >/dev/null 2>&1 || true
adb push garmin-watch.json "/sdcard/Android/data/$PKG/files/garmin.json"
rm -f garmin-watch.json

echo
echo "Done. The watch can now upload runs to Garmin Connect on its own."
echo "Make sure Strava is linked: Garmin Connect -> Settings -> Connected Apps -> Strava."
