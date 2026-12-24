#!/usr/bin/env bash
# Local ADB deployment & Galaxy A20 RAM profiler for Project F.R.I.D.A.Y. v2.
# Target PSS RAM: <= 200 MB (hard ceiling: 300 MB).
set -euo pipefail

PKG="com.friday.assistant.debug"
APK="${1:-}"
MODELS_DIR="${2:-}"

command -v adb >/dev/null || { echo "Error: adb not found"; exit 1; }
echo "=== Connected ADB Devices ==="
adb devices -l

if [[ -n "$APK" ]]; then
  echo "=== Installing APK: $APK ==="
  adb install -r "$APK"
  adb shell pm grant "$PKG" android.permission.RECORD_AUDIO || true
  echo "Note: Enable AccessibilityService manually in Settings -> Accessibility -> Friday Assistant."
fi

if [[ -n "$MODELS_DIR" && -d "$MODELS_DIR" ]]; then
  DEST="/sdcard/Android/data/$PKG/files/models"
  echo "=== Pushing models to $DEST ==="
  adb shell mkdir -p "$DEST"
  adb push "$MODELS_DIR/." "$DEST/"
fi

echo "=== Memory Snapshot (PSS) for $PKG ==="
if adb shell pidof "$PKG" >/dev/null 2>&1; then
  adb shell dumpsys meminfo "$PKG" | grep -E "TOTAL PSS|TOTAL RSS|Native Heap|Dalvik Heap|TOTAL:" || true
else
  echo "App process is not running yet. Launch it or trigger wake word, then re-run:"
  echo "  ./scripts/deploy_and_profile.sh"
fi
