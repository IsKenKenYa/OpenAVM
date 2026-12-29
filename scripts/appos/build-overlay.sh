#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
# Offline Guest-only, resource-only RRO. Keep the local fixture key outside
# the runtime package. Never use a host application or platform signing key.
set -euo pipefail
umask 077
[[ $# == 4 ]] || { echo "usage: $0 SDK WORK OUTPUT OVERLAY_DIR" >&2; exit 2; }
here=$4
sdk=$1
work=$2
output=$3
tools="$sdk/build-tools/37.0.0"
platform="$sdk/platforms/android-37.2/android.jar"
[[ -f "$platform" ]] || platform="$sdk/platforms/android-37/android.jar"
mkdir "$work"
key="$(dirname "$work")/../guest-network-overlay.p12"
if [[ ! -f "$key" ]]; then
    keytool -genkeypair -alias overlay -keyalg RSA -keysize 2048 -validity 3650 \
        -dname "CN=OpenAVM Guest Test Overlay" -keystore "$work/local.p12" \
        -storetype PKCS12 -storepass android -noprompt
    # Parallel initial builds must agree on the same Guest-only signing identity.
    ln "$work/local.p12" "$key" || [[ -f "$key" ]]
fi
"$tools/aapt2" compile --dir "$here/res" -o "$work/resources.zip"
"$tools/aapt2" link --manifest "$here/AndroidManifest.xml" -I "$platform" \
    --auto-add-overlay --no-resource-deduping --no-resource-removal \
    -o "$work/unsigned.apk" "$work/resources.zip"
"$tools/zipalign" 4 "$work/unsigned.apk" "$work/aligned.apk"
signer=(java -jar "$tools/lib/apksigner.jar")
"${signer[@]}" sign --ks "$key" --ks-pass pass:android --v4-signing-enabled false \
    --out "$output" "$work/aligned.apk"
"${signer[@]}" verify "$output"
"$tools/zipalign" -c 4 "$output"
