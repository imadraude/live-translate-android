#!/usr/bin/env bash
set -euo pipefail

# Idempotent setup script for a fresh Linux cloud VM / Codespace / Dev Container.
# Usage:
#   ./scripts/bootstrap-cloud.sh [--skip-build] [--sdk-dir /path/to/android-sdk]

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SDK_DIR="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/android-sdk}}"
CMDLINE_TOOLS_URL="https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip"
SKIP_BUILD=false

while [ "$#" -gt 0 ]; do
  case "$1" in
    --skip-build)
      SKIP_BUILD=true
      shift
      ;;
    --sdk-dir)
      SDK_DIR="$2"
      shift 2
      ;;
    -h|--help)
      sed -n '3,7p' "$0"
      exit 0
      ;;
    *)
      echo "Unknown argument: $1" >&2
      exit 1
      ;;
  esac
done

log() {
  printf '[bootstrap] %s\n' "$*"
}

check_java() {
  if ! command -v java >/dev/null 2>&1; then
    echo "Error: Java (JDK 17 or 21) is required. On Ubuntu/Debian run: sudo apt-get update && sudo apt-get install -y openjdk-21-jdk unzip curl" >&2
    exit 1
  fi
  local ver
  ver="$(java -version 2>&1 | sed -n 's/.*version "\([0-9]*\).*/\1/p' | head -n 1)"
  if [ -z "$ver" ] || [ "$ver" -lt 17 ]; then
    echo "Error: JDK 17+ is required (found Java version '${ver:-unknown}'). Install openjdk-21-jdk." >&2
    exit 1
  fi
  log "Java $ver detected: $(command -v java)"
}

install_cmdline_tools() {
  local tools_bin="$SDK_DIR/cmdline-tools/latest/bin"
  if [ -x "$tools_bin/sdkmanager" ]; then
    log "Android cmdline-tools already installed at $tools_bin"
    return 0
  fi

  command -v curl >/dev/null 2>&1 || { echo "Error: curl is required." >&2; exit 1; }
  command -v unzip >/dev/null 2>&1 || { echo "Error: unzip is required." >&2; exit 1; }

  local tmpdir
  tmpdir="$(mktemp -d)"
  trap 'rm -rf "$tmpdir"' RETURN

  log "Downloading Android command-line tools..."
  curl -fsSL "$CMDLINE_TOOLS_URL" -o "$tmpdir/cmdline-tools.zip"
  unzip -q "$tmpdir/cmdline-tools.zip" -d "$tmpdir"

  mkdir -p "$SDK_DIR/cmdline-tools"
  rm -rf "$SDK_DIR/cmdline-tools/latest"
  mv "$tmpdir/cmdline-tools" "$SDK_DIR/cmdline-tools/latest"
  log "Installed Android cmdline-tools to $SDK_DIR/cmdline-tools/latest"
}

install_sdk_packages() {
  export ANDROID_HOME="$SDK_DIR"
  export ANDROID_SDK_ROOT="$SDK_DIR"
  export PATH="$SDK_DIR/cmdline-tools/latest/bin:$SDK_DIR/platform-tools:$SDK_DIR/build-tools/36.0.0:$PATH"

  if [ -d "$SDK_DIR/platforms/android-36" ] && [ -d "$SDK_DIR/build-tools/36.0.0" ] && [ -d "$SDK_DIR/platform-tools" ]; then
    log "Android SDK 36, build-tools 36.0.0, and platform-tools already installed."
    return 0
  fi

  log "Accepting Android SDK licenses..."
  set +o pipefail
  yes | sdkmanager --sdk_root="$SDK_DIR" --licenses >/dev/null
  set -o pipefail

  log "Installing platform-tools, platforms;android-36, build-tools;36.0.0..."
  sdkmanager --sdk_root="$SDK_DIR" "platform-tools" "platforms;android-36" "build-tools;36.0.0"
}

configure_project() {
  cd "$REPO_ROOT"
  chmod +x gradlew sign-release.sh scripts/*.sh

  local write_local=false
  if [ ! -f local.properties ]; then
    write_local=true
  else
    local current_sdk
    current_sdk="$(sed -n 's/^sdk\.dir=//p' local.properties | head -n 1 | tr -d '\r')"
    if [ -z "$current_sdk" ] || [ ! -d "$current_sdk" ]; then
      write_local=true
    fi
  fi

  if [ "$write_local" = true ]; then
    printf 'sdk.dir=%s\n' "$SDK_DIR" > local.properties
    log "Wrote local.properties -> sdk.dir=$SDK_DIR"
  else
    log "Keeping existing valid local.properties"
  fi
}

check_java
install_cmdline_tools
install_sdk_packages
configure_project

if [ "$SKIP_BUILD" = false ]; then
  log "Running unit tests and assembling debug APK..."
  cd "$REPO_ROOT"
  ./gradlew --no-daemon testDebugUnitTest assembleDebug
  log "Build succeeded! Debug APK: app/build/outputs/apk/debug/app-debug.apk"
else
  log "Setup complete (--skip-build). Run './gradlew testDebugUnitTest assembleDebug' when ready."
fi
