#!/usr/bin/env bash
# Sign a release only after checking its identity, version and pinned certificate.
set -euo pipefail
umask 077
if [[ $# != 3 ]]; then
    echo "Usage: android/sign.sh UNSIGNED_APK KEYSTORE OUTPUT_APK" >&2
    exit 2
fi
: "${ANDROID_HOME:?}" "${ANDROID_KEY_ALIAS:?}" "${ANDROID_KEYSTORE_PASSWORD:?}" "${ANDROID_CERT_SHA256:?}"
: "${RELEASE_VERSION:?}" "${NATIVE_BUILD_NUMBER:?}"
export ANDROID_KEY_PASSWORD="${ANDROID_KEY_PASSWORD:-$ANDROID_KEYSTORE_PASSWORD}"
tools="$ANDROID_HOME/build-tools/36.0.0"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

"$tools/aapt" dump badging "$1" > "$work/manifest"
expected="package: name='app.canabicultarr.prototype' versionCode='$NATIVE_BUILD_NUMBER' versionName='$RELEASE_VERSION'"
if ! grep -Fq "$expected" "$work/manifest" || grep -q '^application-debuggable' "$work/manifest"; then
    echo "Unexpected Android identity, version or debug build." >&2
    exit 1
fi

"$tools/zipalign" -c -P 16 4 "$1"
"$tools/apksigner" sign --ks "$2" --ks-key-alias "$ANDROID_KEY_ALIAS" \
    --ks-pass env:ANDROID_KEYSTORE_PASSWORD --key-pass env:ANDROID_KEY_PASSWORD \
    --v4-signing-enabled false --out "$work/signed.apk" "$1"
"$tools/apksigner" verify --print-certs "$work/signed.apk" > "$work/cert"
actual=$(sed -n 's/^Signer #[0-9][0-9]* certificate SHA-256 digest: //p' "$work/cert")
pinned=$(printf '%s' "$ANDROID_CERT_SHA256" | tr -d ':' | tr '[:upper:]' '[:lower:]')
if [[ ! "$pinned" =~ ^[0-9a-f]{64}$ || "$actual" != "$pinned" ]] || grep -qi 'CN=Android Debug' "$work/cert"; then
    echo "Android signing certificate differs from the release certificate or is a debug key." >&2
    exit 1
fi
mv "$work/signed.apk" "$3"
