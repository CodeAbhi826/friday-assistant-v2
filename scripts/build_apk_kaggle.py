#!/usr/bin/env python3
"""
PROJECT F.R.I.D.A.Y. v2 - KAGGLE CPU APK BUILDER
================================================
Runs on Kaggle CPU (30 GB RAM, zero GPU quota) because the local dev PC
is an Intel Celeron N4000 with 3.6 GB RAM.

Expects Android source unpacked at /kaggle/working/android (or uploaded as a
Kaggle dataset under /kaggle/input/). Downloads the official sherpa-onnx AAR,
sets up OpenJDK 17 + Android SDK/NDK, builds arm64-v8a app-debug.apk, and
writes SHA-256 summary.
"""

import os
import sys
import glob
import shutil
import hashlib
import zipfile
import tarfile
import urllib.request
import subprocess

print("=" * 68)
print("  PROJECT F.R.I.D.A.Y. v2 - KAGGLE CPU APK BUILDER (arm64-v8a)")
print("=" * 68)

WORK_DIR = "/kaggle/working" if os.path.exists("/kaggle/working") else os.path.abspath("./kaggle_apk_work")
ANDROID_DIR = "/tmp/friday-v2-android"
SDK_DIR = "/opt/android-sdk"
SHERPA_AAR_URL = "https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.4/sherpa-onnx-2.0.4.aar"
CMDLINE_TOOLS_URL = "https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip"


def ensure_android_source():
    if os.path.isdir(os.path.join(ANDROID_DIR, "app")):
        return
    # Check /kaggle/input for uploaded project archive
    for zpath in glob.glob("/kaggle/input/**/*android*.zip", recursive=True):
        print(f"[src] Extracting {zpath} -> {WORK_DIR}")
        with zipfile.ZipFile(zpath, "r") as z:
            z.extractall(WORK_DIR)
        if os.path.isdir(os.path.join(ANDROID_DIR, "app")):
            return
    raise RuntimeError(f"Android project not found at {ANDROID_DIR}")


def setup_jdk17() -> str:
    for cand in ["/usr/lib/jvm/java-17-openjdk-amd64", "/opt/jdk-17"]:
        if os.path.isdir(cand):
            return cand
    subprocess.run(["apt-get", "update", "-qq"], check=False)
    res = subprocess.run(["apt-get", "install", "-y", "-qq", "openjdk-17-jdk-headless"], check=False)
    if res.returncode == 0 and os.path.isdir("/usr/lib/jvm/java-17-openjdk-amd64"):
        return "/usr/lib/jvm/java-17-openjdk-amd64"
    raise RuntimeError("Failed to install OpenJDK 17")


def setup_android_sdk(java_home: str):
    env = os.environ.copy()
    env["JAVA_HOME"] = java_home
    env["ANDROID_HOME"] = SDK_DIR
    env["ANDROID_SDK_ROOT"] = SDK_DIR
    sdkmanager = os.path.join(SDK_DIR, "cmdline-tools", "latest", "bin", "sdkmanager")

    if not os.path.exists(sdkmanager):
        os.makedirs(os.path.join(SDK_DIR, "cmdline-tools"), exist_ok=True)
        tz = "/tmp/cmdline-tools.zip"
        urllib.request.urlretrieve(CMDLINE_TOOLS_URL, tz)
        with zipfile.ZipFile(tz, "r") as z:
            z.extractall(os.path.join(SDK_DIR, "cmdline-tools"))
        shutil.move(
            os.path.join(SDK_DIR, "cmdline-tools", "cmdline-tools"),
            os.path.join(SDK_DIR, "cmdline-tools", "latest"),
        )
        os.chmod(sdkmanager, 0o755)

    yes_in = "y\n" * 40
    subprocess.run([sdkmanager, "--licenses"], input=yes_in, text=True, env=env, check=False)
    subprocess.run([
        sdkmanager,
        "platform-tools",
        "platforms;android-35",
        "build-tools;35.0.0",
        "ndk;26.3.11579264",
        "cmake;3.22.1",
    ], env=env, check=True)
    return env


def fetch_sherpa_aar():
    libs_dir = os.path.join(ANDROID_DIR, "app", "libs")
    os.makedirs(libs_dir, exist_ok=True)
    aar_path = os.path.join(libs_dir, os.path.basename(SHERPA_AAR_URL))
    if not os.path.exists(aar_path):
        print(f"[aar] Downloading {SHERPA_AAR_URL}")
        urllib.request.urlretrieve(SHERPA_AAR_URL, aar_path)
    print(f"[aar] Ready: {aar_path} ({os.path.getsize(aar_path)/(1024*1024):.2f} MB)")


def main():
    ensure_android_source()
    java_home = setup_jdk17()
    env = setup_android_sdk(java_home)
    fetch_sherpa_aar()

    with open(os.path.join(ANDROID_DIR, "local.properties"), "w", encoding="utf-8") as f:
        f.write(f"sdk.dir={SDK_DIR}\n")

    gradlew = os.path.join(ANDROID_DIR, "gradlew")
    os.chmod(gradlew, 0o755)
    subprocess.run([gradlew, "assembleDebug", "--no-daemon", "--stacktrace"], cwd=ANDROID_DIR, env=env, check=True)

    apk_src = os.path.join(ANDROID_DIR, "app", "build", "outputs", "apk", "debug", "app-debug.apk")
    apk_dst = os.path.join(WORK_DIR, "friday-v2-debug.apk")
    shutil.copy2(apk_src, apk_dst)
    h = hashlib.sha256(open(apk_dst, "rb").read()).hexdigest()
    print(f"\nBUILD OK: {apk_dst}")
    print(f"Size: {os.path.getsize(apk_dst)/(1024*1024):.2f} MB | SHA-256: {h}")


if __name__ == "__main__":
    main()
