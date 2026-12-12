# Release notes

This file records user-visible changes and known limits. The GitHub Releases
page carries downloadable artifacts when they are available.

## v1.0.2 — smaller download (2026-12-12)

**Status:** published on 2026-12-12 in the
[`v1.0.2` GitHub release](https://github.com/bilidoger-nicetomeetyou/naoacrtoc/releases/tag/v1.0.2).
The APK and `SHA256SUMS` are attached together.

- Version: `1.0.2` / versionCode 12.
- Artifact: `naoacrtoc-1.0.2-lite-arm64.apk`.
- ABI: `arm64-v8a` only.
- Size: 41,816,950 bytes (signed), down from 162,419,652 bytes in v1.0.1.
- SHA-256:
  `9ea2f700c3dc8127e5625e1820f233004ad3675199ba6706ddd5edd7cea8c656`.
- Signing certificate SHA-256:
  `C3:09:D0:6B:CA:AA:60:A1:00:44:AA:E8:B5:8C:59:69:5E:D7:16:BB:2A:84:B5:DE:F8:23:B9:47:61:12:A6:E7`.
- Build changes only: `LLAMA_BUILD_COMMON` is off because the JNI bridge does
  not link the ~67 MB `libllama-common.so`; the unused `common` include path is
  removed; and the app module now declares the NDK version so AGP runs
  `llvm-strip` on the native libraries. No model weights are bundled.

### Verification

- `apksigner verify --print-certs`: PASS, V3.0 signer; the certificate digest
  matches v1.0.1.
- `zipalign -c -v 4`: PASS.
- `aapt dump badging`: versionCode 12, versionName 1.0.2, `arm64-v8a` only.
- Native dependency closure: PASS; every `DT_NEEDED` library is packaged.
- `libllama-common.so` is absent; no `.debug_` sections remain in the packaged
  shared libraries.
- Android 17 (API 37) x86_64 emulator smoke test of the Full debug build: the
  app launches to the main screen without native-link failures.
- No real-device test. There is no performance or speech-quality claim.

### Upgrade

Install over v1.0.1 without uninstalling; the signing certificate and
application ID are unchanged.

## v1.0.1 — first signed Lite APK (2026-12-12)

**Status:** published on 2026-12-12 in the
[`v1.0.1` GitHub release](https://github.com/bilidoger-nicetomeetyou/naoacrtoc/releases/tag/v1.0.1).
The APK and `SHA256SUMS` are attached together.

- Version: `1.0.1` / versionCode 11.
- Artifact: `naoacrtoc-1.0.1-lite-arm64.apk`.
- ABI: `arm64-v8a` only.
- Size: 162,419,652 bytes (signed).
- SHA-256:
  `625023433faf69d15d356356b881850e34b034f828d630494e99c6eaffa65f4d`.
- Signing certificate SHA-256:
  `C3:09:D0:6B:CA:AA:60:A1:00:44:AA:E8:B5:8C:59:69:5E:D7:16:BB:2A:84:B5:DE:F8:23:B9:47:61:12:A6:E7`.
- Built from the v1.0.1 source tree; no model weights are bundled.
- First run downloads the speech pack (~434 MiB, 377 files); the optional
  Qwen3-0.6B model is ~409 MiB.

### Verification

- Offline one-command check: download the APK and `SHA256SUMS` into the same
  directory, then run `bash tools/verify-release.sh <apk>` (or pass the sums
  file explicitly:
  `bash tools/verify-release.sh <apk> <SHA256SUMS>`). It verifies the
  SHA-256 hash and, when Android build-tools are available, prints the
  package, versionCode, versionName, native ABIs, and signing certificate
  SHA-256. See [`tools/verify-release.sh`](tools/verify-release.sh).
- `apksigner verify --print-certs`: PASS, V3.0 signer.
- `zipalign -c -v 4`: PASS.
- `aapt dump badging`: versionCode 11, versionName 1.0.1, `arm64-v8a` only.
- `assets/` contains only `model-manifest.json` and
  `vad/silero_vad.onnx`; no `.gguf` or `assets/install/`.
- The GitHub asset digest reported for the uploaded APK is
  `sha256:625023433faf69d15d356356b881850e34b034f828d630494e99c6eaffa65f4d`,
  matching the local build.
- Range checks of the first and last 1 MiB of the published download matched
  the local artifact byte for byte.
- The attached `SHA256SUMS` is 97 bytes and contains the same hash.

### Known limits

Same as v1.0.0 below. The validation baseline is an Android 17 (API 37)
emulator; real-device behavior depends on the device, ROM, and microphone.
There is no store release.

### Upgrade

This is the first signed binary release. If a previous debug or unsigned build
is installed, uninstall it before installing this APK because the signing
certificate differs. Future naoacrtoc releases must use the same signing key to
update in place.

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
