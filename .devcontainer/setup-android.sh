#!/usr/bin/env bash
# Runs once when the Codespace is created: installs the Android SDK pieces the app needs
# (compileSdk 34) and points Gradle at them. Java 17 and Gradle 8.7 come from devcontainer.json.
set -euo pipefail

SDK="${ANDROID_HOME:-$HOME/android-sdk}"
if [ ! -x "$SDK/cmdline-tools/latest/bin/sdkmanager" ]; then
  mkdir -p "$SDK/cmdline-tools"
  curl -fsSL -o /tmp/cmdline-tools.zip https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip
  unzip -q -o /tmp/cmdline-tools.zip -d "$SDK/cmdline-tools"
  rm -rf "$SDK/cmdline-tools/latest"
  mv "$SDK/cmdline-tools/cmdline-tools" "$SDK/cmdline-tools/latest"
  rm /tmp/cmdline-tools.zip
fi

SDKMANAGER="$SDK/cmdline-tools/latest/bin/sdkmanager"
yes | "$SDKMANAGER" --licenses > /dev/null || true
"$SDKMANAGER" "platform-tools" "platforms;android-34" "build-tools;34.0.0"

# local.properties is git-ignored; it tells Gradle where the SDK is.
echo "sdk.dir=$SDK" > "$(dirname "$0")/../android/local.properties"
echo "Android SDK ready at $SDK. Build with: cd android && gradle assembleDebug"
