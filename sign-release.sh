#!/bin/sh
set -eu
cd "$(dirname "$0")"
keydir="$HOME/.android/live-translate"
input="app/build/outputs/apk/release/app-release-unsigned.apk"
mkdir -p apk
apksigner sign --ks "$keydir/signing.p12" --ks-pass "file:$keydir/pass" \
  --out apk/LiveTranslate.apk "$input"
apksigner verify --verbose apk/LiveTranslate.apk
