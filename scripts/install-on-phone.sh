#!/usr/bin/env bash
set -euo pipefail

# Install LiveTranslate.apk onto a connected Android device via ADB (cloud/PC)
# or directly on-device via Termux + Shizuku (~/rish), and ensure DUMP permission.
#
# Usage:
#   ./scripts/install-on-phone.sh [path/to/LiveTranslate.apk | --release [tag]]
# Examples:
#   ./scripts/install-on-phone.sh apk/LiveTranslate.apk
#   ./scripts/install-on-phone.sh --release          # downloads latest GitHub release
#   ./scripts/install-on-phone.sh --release v1.2     # downloads specific release

PKG="ua.livetranslate.app"
REPO="imadraude/live-translate-android"
APK_PATH=""
TMP_DIR=""

cleanup() {
  if [ -n "$TMP_DIR" ] && [ -d "$TMP_DIR" ]; then
    rm -rf "$TMP_DIR"
  fi
}
trap cleanup EXIT

if [ "${1:-}" = "--release" ]; then
  command -v gh >/dev/null 2>&1 || { echo "Error: GitHub CLI (gh) is required for --release." >&2; exit 1; }
  TMP_DIR="$(mktemp -d)"
  TAG="${2:-}"
  if [ -n "$TAG" ]; then
    gh release download "$TAG" -R "$REPO" -p "LiveTranslate.apk" -D "$TMP_DIR" --clobber
  else
    gh release download -R "$REPO" -p "LiveTranslate.apk" -D "$TMP_DIR" --clobber
  fi
  APK_PATH="$TMP_DIR/LiveTranslate.apk"
else
  APK_PATH="${1:-apk/LiveTranslate.apk}"
fi

[ -f "$APK_PATH" ] || { echo "Error: APK not found at '$APK_PATH'." >&2; exit 1; }

if [ -n "${TERMUX_VERSION:-}" ] && [ -x "$HOME/rish" ]; then
  echo "[install] Installing via Termux + Shizuku (rish)..."
  # Pipe through /data/local/tmp because shell (uid 2000) cannot read Termux home directly.
  cat "$APK_PATH" | "$HOME/rish" -c "cat > /data/local/tmp/LiveTranslate.apk && pm install -r /data/local/tmp/LiveTranslate.apk && rm -f /data/local/tmp/LiveTranslate.apk"
  "$HOME/rish" -c "pm grant $PKG android.permission.DUMP"
  echo "[install] Done! Installed and granted android.permission.DUMP."
elif command -v adb >/dev/null 2>&1; then
  echo "[install] Installing via ADB..."
  adb install -r "$APK_PATH"
  adb shell pm grant "$PKG" android.permission.DUMP
  echo "[install] Done! Installed and granted android.permission.DUMP."
else
  echo "Error: neither adb nor Termux ~/rish found." >&2
  exit 1
fi
