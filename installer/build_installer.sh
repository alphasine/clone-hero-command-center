#!/usr/bin/env bash
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
APP_VERSION="${APP_VERSION:-2.6.1}"
APK_SRC="${APK_PATH:-$REPO_ROOT/android-app/app/build/outputs/apk/debug/app-debug.apk}"
OUT_DIR="$REPO_ROOT/dist-release"
OUT_EXE="$OUT_DIR/CloneHeroCommandCenter-Setup.exe"
OUT_APK="$OUT_DIR/CloneHeroCommandCenter-v${APP_VERSION}.apk"

if ! command -v makensis >/dev/null 2>&1; then
  echo "ERROR: makensis (NSIS) is required. Install with: sudo apt-get install -y nsis" >&2
  exit 1
fi

if [[ ! -f "$APK_SRC" ]]; then
  echo "ERROR: Built APK not found at $APK_SRC" >&2
  echo "Build it first with: (cd android-app && ./gradlew assembleDebug)" >&2
  exit 1
fi

STAGE_DIR="$(mktemp -d /tmp/chcc-installer-stage.XXXXXX)"
trap 'rm -rf "$STAGE_DIR"' EXIT

echo "Staging installer payload in $STAGE_DIR ..."
mkdir -p "$STAGE_DIR/pc-daemon" "$STAGE_DIR/suno2ch" "$STAGE_DIR/app" "$STAGE_DIR/scripts" "$STAGE_DIR/starter-songs" "$STAGE_DIR/licenses" "$OUT_DIR"

cp "$REPO_ROOT/LICENSE" "$STAGE_DIR/"
cp "$REPO_ROOT/config.example.json" "$STAGE_DIR/"
cp -a "$REPO_ROOT/licenses/." "$STAGE_DIR/licenses/"

# Copy pc-daemon and suno2ch excluding caches and test artifacts
cp -a "$REPO_ROOT/pc-daemon/." "$STAGE_DIR/pc-daemon/"
cp -a "$REPO_ROOT/suno2ch/." "$STAGE_DIR/suno2ch/"
find "$STAGE_DIR/pc-daemon" "$STAGE_DIR/suno2ch" \( -name '__pycache__' -o -name '.pytest_cache' -o -name 'node_modules' \) -type d -exec rm -rf {} +
find "$STAGE_DIR/pc-daemon" "$STAGE_DIR/suno2ch" -name '*.pyc' -type f -delete

# Copy installer PowerShell scripts
cp "$REPO_ROOT/installer/post_install.ps1" "$STAGE_DIR/scripts/"
cp "$REPO_ROOT/installer/open_pair_qr.ps1" "$STAGE_DIR/scripts/"
cp "$REPO_ROOT/installer/start_daemon.ps1" "$STAGE_DIR/scripts/"

# Copy optional starter songs (README.md + any song folders)
cp -a "$REPO_ROOT/installer/starter-songs/." "$STAGE_DIR/starter-songs/"

# Copy Android APK into bundled app/ directory AND dist-release/
cp "$APK_SRC" "$STAGE_DIR/app/CloneHeroCommandCenter.apk"
cp "$APK_SRC" "$OUT_APK"

echo "Building Windows installer $OUT_EXE with makensis..."
makensis -V2 \
  -DAPP_VERSION="$APP_VERSION" \
  -DSTAGE_DIR="$STAGE_DIR" \
  -DOUT_FILE="$OUT_EXE" \
  "$REPO_ROOT/installer/CloneHeroCommandCenter.nsi"

echo ""
echo "Build complete:"
ls -lh "$OUT_EXE" "$OUT_APK"
file "$OUT_EXE"
sha256sum "$OUT_EXE" "$OUT_APK"
