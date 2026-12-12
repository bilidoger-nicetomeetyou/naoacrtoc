# Release notes

This file records user-visible changes and known limits. The GitHub Releases
page carries downloadable artifacts when they are available.

## v1.0.0 — source baseline (2026-12-11)

The public source tree is at 1.0.0 / versionCode 10. The current source builds
a model-free Lite APK; APKs and model weights are not tracked. **No signed APK
is published in GitHub Releases yet.**

### What is in the APK

- Compose UI, foreground pet service, speech pipeline, and the llama.cpp JNI
  bridge.
- `app/src/main/assets/model-manifest.json` and Silero VAD only. No ASR, TTS,
  or LLM weights.
- Lite: `arm64-v8a`. Full: `arm64-v8a` + `x86_64`.

### First run

1. Install the APK and open the app.
2. Download the speech pack (~434 MiB, 377 files). Downloads are resumable and
   every file is checked by size and SHA-256 before it is used.
3. Optionally download Qwen3-0.6B (~409 MiB) from Settings to enable full
   conversations instead of rule-based replies.

### Build from source

See the README Quick start. You need JDK 26, Android SDK 36, NDK 29.x, CMake
3.31.6, and the sherpa-onnx runtime AAR. Model weights are not needed to
compile the normal APK.

### Known limits

- No signed public APK yet; build from source.
- The first model download needs network access to `hf-mirror.com`. After the
  download, speech recognition, conversation, and speech output work offline.
- The validation baseline is an Android 17 (API 37) emulator. Real-device
  behavior depends on the device, ROM, and microphone; state what you tested.
- Speech quality and accuracy depend on the downloaded models. There is no
  general accuracy claim or benchmark.
- There is no store release. Google Play and F-Droid packaging are not done.

### Licenses

Code is MIT licensed. Models and third-party components keep their original
licenses; see `THIRD_PARTY_NOTICES.md` and `LICENSES/`.

### Reporting

Use the issue templates for reproducible bugs and feature requests. For
security reports, see [SECURITY.md](SECURITY.md).
