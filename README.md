# naoacrtoc — offline Android desktop pet with llama.cpp voice chat

**English** | [简体中文](README.zh-CN.md)

A fully offline floating desktop pet for Android: microphone input → on-device
language model → neural speech output, with Chinese and English conversation
out of the box. The app does **not** use the system TTS or system ASR engines
(frozen constraint F-02); every voice capability ships with its own neural
model.

## Highlights

- **Offline by default** — speech recognition, reasoning, and speech synthesis
  run on the device. The Full build has no network permission at all.
- **Floating pet** — a foreground service keeps the pet above other apps; tap
  to talk, long-press to open the main screen.
- **Continuous conversation** — optional hands-free mode that starts listening
  immediately and resumes listening after each reply.
- **Bilingual UI and speech** — English is the default UI language, with a
  Simplified Chinese (`zh-CN`) translation and per-app language selection.
- **Two builds** — `full` bundles the LLM; `lite` ships ASR + TTS only and can
  download Qwen3-0.6B on demand after an explicit tap.
- **No accounts, no telemetry** — voice and chat content never leave the
  device. The Lite build requests `INTERNET` only for the optional model
  download.

## Status

This is an actively developed project. Build and UI behavior are validated on
an Android 17 (API 37) emulator; the published Lite APK targets `arm64-v8a`
only. There is no store release yet, and the R8/release build still needs a
machine with more memory. The public repository contains source only; APKs and
model assets are not tracked.

## Quick start

```bash
# 1. Environment: SDK components + vendored llama.cpp (no sudo)
bash tools/bootstrap.sh

# 2. Fetch models and runtime assets
bash tools/fetch-models.sh all

# 3. Package a model set into the APK
bash tools/package-models.sh --full   # Full: ASR + LLM + TTS
# or
bash tools/package-models.sh --lite   # Lite: ASR + TTS, no LLM

# 4. Build the matching variant (Lite is arm64-v8a only)
bash tools/gradlew.sh :app:assembleFullDebug
# or
bash tools/gradlew.sh :app:assembleLiteDebug

# 5. Verify, including frozen-constraint static checks
bash tools/verify-models.sh
```

### Full vs Lite

| Variant | Model set | Description |
|---|---|---|
| `full` | ASR + LLM + TTS | Complete offline voice conversation |
| `lite` | ASR + TTS | No LLM, smaller APK; deterministic rule-based replies by default. Qwen3-0.6B can be downloaded from Settings to enable full conversation. |

Both variants require the matching `package-models.sh` run. `--lite` removes
every `.gguf` under `assets/install/`; after building you can confirm with
`unzip -l .../app-lite-debug.apk | grep '\.gguf$'`.

Lite stays offline unless the user taps **Download LLM**. The download is
verified against an exact size and SHA-256, written to a `.part` file, and
atomically promoted; after a restart the app uses the downloaded model.

## Architecture

```text
MainActivity (Compose)
  └─ PetService (foreground service, microphone)
       ├─ overlay window (TYPE_APPLICATION_OVERLAY)
       └─ VoicePipeline
            ├─ AsrEngine  — sherpa-onnx
            ├─ LlmPort    — llama.cpp JNI
            └─ TtsEngine  — sherpa-onnx
```

Modules: `app` (UI and pet), `core` (pure logic), `llamacpp` (JNI).
Dependencies point one way: `app → core`, `app → llamacpp`,
`llamacpp → third_party`.

## Tech stack

| Item | Value |
|---|---|
| Gradle / AGP / JDK | 9.6.0 / 9.4.1 / 26 |
| compileSdk / targetSdk / minSdk | 36 / 36 / 26 |
| NDK / CMake | 29.x / 3.31.6 |
| LLM | llama.cpp b11681 (vendored; KleidiAI arm64 only; ADR-014) |
| Speech | sherpa-onnx 1.13.8 official AAR |
| ABI | arm64-v8a (Lite), arm64-v8a + x86_64 (Full) |

## Models

| Purpose | Model | Size |
|---|---|---|
| LLM | Qwen3-0.6B Q4_K_M | 397 MB |
| ASR | SenseVoice-Small int8 | 242 MB |
| TTS | Kokoro-82M multi-lang v1_1 int8 | 215 MB |

Full is about 854 MB of uncompressed assets; Lite (without the LLM) is about
457 MB. `tools/fetch-models.sh` lists the exact sources and sizes.

## Privacy

- Microphone audio is processed locally by the bundled ASR model.
- Chat history and synthesized audio stay in app storage.
- The Full build declares no network permission.
- The Lite build declares `INTERNET` only for the user-initiated Qwen3
  download from `hf-mirror.com`; no audio or chat content is uploaded.

## Governance

The project keeps the original governance documents:

- `AGENTS.md` — binding rules, frozen surfaces, and gate syntax
- `.opencode/agent/*.md` — role-specific instructions
- `framework/docs/adr/` — architecture decision records
- `framework/freeze/` — frozen surfaces F-01 to F-08
- `framework/docs/PROJECT-000/` — architecture baseline, task cards, risks
- `framework/STATUS.yaml` — project status

Read `AGENTS.md` before contributing.

## License

Code is MIT licensed. Models and third-party components keep their original
licenses (Apache-2.0 / MIT); see `THIRD_PARTY_NOTICES.md` and
`framework/docs/PROJECT-000/05-risk-and-gates.md`.

---

**English** | [简体中文](README.zh-CN.md)
