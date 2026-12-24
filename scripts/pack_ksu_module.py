#!/usr/bin/env python3
"""
Packs dist/friday-v2-debug.apk into a flashable KernelSU Next / Magisk module zip
(dist/friday-privapp-ksu.zip) placing Friday Assistant in /system/priv-app with
CAPTURE_AUDIO_HOTWORD + privileged permissions.
"""
import os
import zipfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
APK = os.path.join(ROOT, "dist", "friday-v2-debug.apk")
MOD_DIR = os.path.join(ROOT, "ksu_module")
OUT_ZIP = os.path.join(ROOT, "dist", "friday-privapp-ksu.zip")

assert os.path.exists(APK), f"Missing APK: {APK}"

with zipfile.ZipFile(OUT_ZIP, "w", zipfile.ZIP_DEFLATED) as z:
    z.write(os.path.join(MOD_DIR, "module.prop"), "module.prop")
    z.write(
        os.path.join(MOD_DIR, "system/etc/permissions/privapp-permissions-com.friday.assistant.xml"),
        "system/etc/permissions/privapp-permissions-com.friday.assistant.xml",
    )
    z.write(APK, "system/priv-app/FridayAssistant/FridayAssistant.apk")

print(f"Created KernelSU Next module: {OUT_ZIP} ({os.path.getsize(OUT_ZIP)/(1024*1024):.2f} MB)")
