#!/usr/bin/env bash
# Each hosted Ubuntu runner needs its own API 36 image and KVM access.
set -euo pipefail

test -c /dev/kvm
sudo chown "$(id -u)" /dev/kvm
"$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" "platform-tools" "build-tools;36.0.0" \
    "emulator" "system-images;android-36;google_apis;x86_64"
"$ANDROID_HOME/emulator/emulator" -accel-check
