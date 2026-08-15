#!/usr/bin/env bash
# One-time: install the Android SDK command-line tools (no Android Studio needed).
set -euo pipefail

SDK="${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}"
CLT_ZIP="commandlinetools-linux-11076708_latest.zip"

echo ">> installing Android SDK into $SDK"
mkdir -p "$SDK/cmdline-tools"

if [ ! -d "$SDK/cmdline-tools/latest" ]; then
    tmp=$(mktemp -d)
    curl -L -o "$tmp/clt.zip" "https://dl.google.com/android/repository/$CLT_ZIP"
    unzip -q "$tmp/clt.zip" -d "$tmp"
    mv "$tmp/cmdline-tools" "$SDK/cmdline-tools/latest"
    rm -rf "$tmp"
fi

export ANDROID_SDK_ROOT="$SDK"
SDKMANAGER="$SDK/cmdline-tools/latest/bin/sdkmanager"

# --sdk_root is required, otherwise sdkmanager installs relative to cmdline-tools/
yes | "$SDKMANAGER" --sdk_root="$SDK" --licenses > /dev/null
"$SDKMANAGER" --sdk_root="$SDK" "platform-tools" "platforms;android-34" "build-tools;34.0.0"

echo "sdk.dir=$SDK" > "$(dirname "$0")/local.properties"

cat <<EOF

Done. Add to ~/.bashrc if you want it permanently:

    export ANDROID_SDK_ROOT="$SDK"
    export PATH="\$PATH:\$ANDROID_SDK_ROOT/platform-tools"

EOF
