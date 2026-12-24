#!/usr/bin/env python3
"""
Fetch & prepare verified INT8 sherpa-onnx speech models for Project F.R.I.D.A.Y. (v2).
Target: Samsung Galaxy A20 (3 GB RAM, Android 11, arm64-v8a) — <= 200 MB total runtime RAM.

Bundles:
1. Streaming Zipformer English 20M (INT8) — real-time STT (~30 MB disk)
2. Zipformer KWS GigaSpeech 3.3M (INT8) — open-vocabulary wake word (~15 MB disk)
   Generates tokenized keywords.txt for "HEY FRIDAY" and "HEY JARVIS".
"""

import os
import sys
import shutil
import tarfile
import urllib.request
import subprocess

WORK_DIR = "/kaggle/working" if os.path.exists("/kaggle/working") else os.path.abspath("./build_models")
OUT_DIR = os.path.join(WORK_DIR, "sherpa_models")
os.makedirs(OUT_DIR, exist_ok=True)

STT_NAME = "sherpa-onnx-streaming-zipformer-en-20M-2023-02-17"
STT_URL = f"https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/{STT_NAME}.tar.bz2"

KWS_NAME = "sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01"
KWS_URL = f"https://github.com/k2-fsa/sherpa-onnx/releases/download/kws-models/{KWS_NAME}.tar.bz2"

WAKE_PHRASES = [
    "HEY FRIDAY :1.5 #0.35 @HEY_FRIDAY",
    "HEY JARVIS :1.5 #0.35 @HEY_JARVIS",
]


def download_and_extract(url: str, dest_dir: str, name: str) -> str:
    archive_path = os.path.join(dest_dir, f"{name}.tar.bz2")
    extracted_dir = os.path.join(dest_dir, name)
    if os.path.isdir(extracted_dir):
        print(f"[skip] Already extracted: {extracted_dir}")
        return extracted_dir
    if not os.path.exists(archive_path):
        print(f"[download] {url}")
        urllib.request.urlretrieve(url, archive_path)
    print(f"[extract] {archive_path}")
    with tarfile.open(archive_path, "r:bz2") as tar:
        tar.extractall(dest_dir)
    os.remove(archive_path)
    return extracted_dir


def pick_int8_or_fp32(src_dir: str, prefix: str) -> str:
    """Prefer int8 ONNX model file to keep Galaxy A20 RAM/disk minimal."""
    candidates = [
        f for f in os.listdir(src_dir)
        if f.startswith(prefix) and f.endswith(".onnx")
    ]
    int8 = [f for f in candidates if "int8" in f]
    chosen = sorted(int8)[0] if int8 else sorted(candidates)[0]
    return os.path.join(src_dir, chosen)


def copy_compact_bundle(src_dir: str, target_dir: str, label: str):
    os.makedirs(target_dir, exist_ok=True)
    for prefix in ("encoder", "decoder", "joiner"):
        src = pick_int8_or_fp32(src_dir, prefix)
        dst_name = f"{prefix}.int8.onnx" if "int8" in os.path.basename(src) else f"{prefix}.onnx"
        dst = os.path.join(target_dir, dst_name)
        shutil.copy2(src, dst)
        print(f"  [{label}] {os.path.basename(src)} -> {dst_name} ({os.path.getsize(dst)/(1024*1024):.2f} MB)")
    for extra in ("tokens.txt", "bpe.model"):
        ep = os.path.join(src_dir, extra)
        if os.path.exists(ep):
            shutil.copy2(ep, os.path.join(target_dir, extra))
            print(f"  [{label}] copied {extra}")


def generate_keywords_txt(kws_target: str):
    """Write raw & BPE-tokenized keywords.txt if sentencepiece is available."""
    raw_path = os.path.join(kws_target, "keywords_raw.txt")
    with open(raw_path, "w", encoding="utf-8") as f:
        for line in WAKE_PHRASES:
            f.write(line + "\n")

    kw_path = os.path.join(kws_target, "keywords.txt")
    bpe_model = os.path.join(kws_target, "bpe.model")
    if os.path.exists(bpe_model):
        try:
            subprocess.run([sys.executable, "-m", "pip", "install", "-q", "sentencepiece"], check=False)
            import sentencepiece as spm
            sp = spm.SentencePieceProcessor(model_file=bpe_model)
            with open(kw_path, "w", encoding="utf-8") as out:
                for line in WAKE_PHRASES:
                    # Split phrase from optional :boost #threshold @tag tokens
                    parts = line.split()
                    meta = [p for p in parts if p.startswith((":", "#", "@"))]
                    phrase = " ".join(p for p in parts if not p.startswith((":", "#", "@")))
                    pieces = sp.encode(phrase.upper(), out_type=str)
                    out.write(" ".join(pieces + meta) + "\n")
            print(f"  [kws] Generated BPE-tokenized {kw_path}")
            return
        except Exception as e:
            print(f"  [kws] Warning: sentencepiece tokenization failed ({e}), writing raw keywords.")

    shutil.copy2(raw_path, kw_path)
    print(f"  [kws] Wrote {kw_path} (tokenize with sherpa-onnx bpe.model before device deploy)")


def dir_size_mb(path: str) -> float:
    total = 0
    for root, _, files in os.walk(path):
        for fn in files:
            total += os.path.getsize(os.path.join(root, fn))
    return total / (1024 * 1024)


def main():
    print("=" * 68)
    print("  PROJECT F.R.I.D.A.Y. v2 - SHERPA-ONNX MODEL FETCHER (INT8)")
    print("=" * 68)

    dl_tmp = os.path.join(WORK_DIR, "_dl_tmp")
    os.makedirs(dl_tmp, exist_ok=True)

    stt_src = download_and_extract(STT_URL, dl_tmp, STT_NAME)
    kws_src = download_and_extract(KWS_URL, dl_tmp, KWS_NAME)

    stt_dst = os.path.join(OUT_DIR, "stt")
    kws_dst = os.path.join(OUT_DIR, "kws")

    print("\nPacking compact INT8 STT bundle...")
    copy_compact_bundle(stt_src, stt_dst, "stt")

    print("\nPacking compact INT8 KWS bundle...")
    copy_compact_bundle(kws_src, kws_dst, "kws")
    generate_keywords_txt(kws_dst)

    print(f"\nBundle sizes:")
    print(f"  STT (Streaming Zipformer 20M): {dir_size_mb(stt_dst):.2f} MB")
    print(f"  KWS (Zipformer GigaSpeech 3.3M): {dir_size_mb(kws_dst):.2f} MB")
    print(f"  TOTAL sherpa-onnx models: {dir_size_mb(OUT_DIR):.2f} MB")
    print(f"Saved to: {OUT_DIR}")


if __name__ == "__main__":
    main()
