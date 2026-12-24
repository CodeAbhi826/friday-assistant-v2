# Project F.R.I.D.A.Y. v2 (Offline On-Device Android Voice Assistant)

Private, zero-Google, **≤ 200 MB target RAM (300 MB hard ceiling)** offline voice assistant targeting the **Samsung Galaxy A20** (Android 11 / Exynos 7884 / 3 GB RAM).

## Architecture
1. **Wake Word (`SherpaKwsEngine.kt`)**: `sherpa-onnx` Zipformer KWS 3.3M INT8 (`numThreads=1`), open-vocab via `keywords.txt` (`HEY FRIDAY`, `HEY JARVIS`).
2. **STT (`SherpaAsrEngine.kt`)**: `sherpa-onnx` Streaming Zipformer English 20M INT8 (`numThreads=2`), loaded sequentially and released immediately after transcription.
3. **NLU / Brain (`FridayBrainEngine.kt` + `DeterministicCommandRouter.kt`)**: Deterministic fast-path router (0 MB) with fallback to custom 18M Llama-based Brain SLM (`friday_brain_q4_k_m.gguf`, ~11 MB) via `llama.cpp` JNI.
4. **Actions (`RootActionExecutor.kt` + `FridayAccessibilityService.kt`)**: Standard Android intents + unrooted `AccessibilityService` automation.
5. **Feedback Loop (`FeedbackLogger.kt`)**: Zero-RAM local JSONL logger (`/sdcard/Download/friday_feedback/brain_corrections.jsonl`) for periodic retraining with 15× correction oversampling.
6. **TTS**: Deferred for v1 to save ~25–50 MB disk & RAM.

## Compute Split
Your dev PC (Intel Celeron N4000, 3.6 GB RAM) handles source editing, git, and `adb` profiling. **Both ML training and APK builds run on Kaggle:**
- `ml/train_brain.py` — Train 18M Brain SLM, export GGUF Q4_K_M, run 10-prompt verification, bundle `assistant_assets.zip` (Kaggle T4 GPU).
- `ml/fetch_sherpa_models.py` — Fetch & prepare compact INT8 `sherpa-onnx` STT & KWS bundles + tokenized `keywords.txt`.
- `scripts/build_apk_kaggle.py` — Build `arm64-v8a` debug APK with OpenJDK 17, NDK 26.3, CMake, and `sherpa-onnx` AAR (Kaggle CPU).
- `scripts/deploy_and_profile.sh` — Install APK, push models, and check `dumpsys meminfo` PSS RAM on the Galaxy A20.
