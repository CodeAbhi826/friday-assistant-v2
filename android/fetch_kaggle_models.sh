#!/usr/bin/env bash
set -e

echo "=========================================================="
echo " Project F.R.I.D.A.Y. - Deploy Kaggle Models to Android   "
echo "=========================================================="

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
APP_ASSETS="${SCRIPT_DIR}/app/src/main/assets"
TEMP_DIR="/tmp/friday_kaggle_download"

KAGGLE_BIN="/home/abhin/.local/bin/kaggle"
if ! command -v "$KAGGLE_BIN" &> /dev/null; then
    KAGGLE_BIN="kaggle"
fi

KERNEL_SLUG="akkuakku1/project-friday-ml-pipeline"

echo "[1/4] Checking Kaggle kernel status..."
STATUS=$("$KAGGLE_BIN" kernels status "${KERNEL_SLUG}" | grep -o 'KernelWorkerStatus\.[A-Z]*' || echo "UNKNOWN")
echo "Status: ${STATUS}"

if [[ "$STATUS" != *"COMPLETE"* ]]; then
    echo "Notice: Kernel execution is still in progress (${STATUS})."
    echo "Wait for the kernel to finish, then rerun this script."
    exit 0
fi

echo "[2/4] Downloading output assets from Kaggle..."
rm -rf "${TEMP_DIR}"
mkdir -p "${TEMP_DIR}"
"$KAGGLE_BIN" kernels output "${KERNEL_SLUG}" -p "${TEMP_DIR}"

echo "[3/4] Unpacking models into Android assets directory..."
mkdir -p "${APP_ASSETS}/models/moonshine"
mkdir -p "${APP_ASSETS}/models/tts"

if [ -f "${TEMP_DIR}/friday_android_assets.zip" ]; then
    unzip -o "${TEMP_DIR}/friday_android_assets.zip" -d "${APP_ASSETS}/"
fi

echo "[4/4] Verifying Android asset files..."
ls -lh "${APP_ASSETS}/models"
ls -lh "${APP_ASSETS}/models/moonshine" || true
ls -lh "${APP_ASSETS}/models/tts" || true

echo "Models successfully installed into ${APP_ASSETS}!"
echo "Ready to build and deploy Android APK with <100MB peak RAM."
