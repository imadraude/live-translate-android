#!/usr/bin/env sh
set -eu
cd "$(dirname "$0")"

keydir="${SIGNING_KEY_DIR:-$HOME/.android/live-translate}"
keystore="${SIGNING_KEYSTORE:-$keydir/signing.p12}"
pass_file="${SIGNING_PASS_FILE:-$keydir/pass}"
input="${1:-app/build/outputs/apk/release/app-release-unsigned.apk}"
output="${2:-apk/LiveTranslate.apk}"

find_apksigner() {
  if command -v apksigner >/dev/null 2>&1; then
    command -v apksigner
    return 0
  fi

  sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
  if [ -z "$sdk" ] && [ -f local.properties ]; then
    sdk="$(sed -n 's/^sdk\.dir=//p' local.properties | head -n 1 | tr -d '\r')"
  fi
  if [ -n "$sdk" ]; then
    if [ -x "$sdk/build-tools/36.0.0/apksigner" ]; then
      printf '%s\n' "$sdk/build-tools/36.0.0/apksigner"
      return 0
    fi
    if [ -d "$sdk/build-tools" ]; then
      latest="$(ls -1 "$sdk/build-tools" | sort | tail -n 1)"
      if [ -n "$latest" ] && [ -x "$sdk/build-tools/$latest/apksigner" ]; then
        printf '%s\n' "$sdk/build-tools/$latest/apksigner"
        return 0
      fi
    fi
  fi
  return 1
}

APKSIGNER="$(find_apksigner)" || {
  echo "Error: apksigner not found. Add Android build-tools to PATH or set ANDROID_HOME." >&2
  exit 1
}

[ -f "$input" ] || {
  echo "Error: unsigned APK not found at '$input'. Run ./gradlew assembleRelease first." >&2
  exit 1
}

[ -f "$keystore" ] || {
  echo "Error: keystore not found at '$keystore'." >&2
  exit 1
}

mkdir -p "$(dirname "$output")"

if [ -n "${SIGNING_KEYSTORE_PASSWORD:-}" ]; then
  "$APKSIGNER" sign \
    --ks "$keystore" \
    --ks-pass "env:SIGNING_KEYSTORE_PASSWORD" \
    --out "$output" "$input"
else
  [ -f "$pass_file" ] || {
    echo "Error: password file not found at '$pass_file' (or set SIGNING_KEYSTORE_PASSWORD)." >&2
    exit 1
  }
  "$APKSIGNER" sign \
    --ks "$keystore" \
    --ks-pass "file:$pass_file" \
    --out "$output" "$input"
fi

"$APKSIGNER" verify --verbose --print-certs "$output"
