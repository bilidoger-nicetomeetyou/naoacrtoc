# Third-Party Notices

`naoacrtoc` source code is released under the MIT license (see `LICENSE`).

The application depends on or bundles the following third-party components and
models. Their license texts are reproduced in `LICENSES/`.

## Build and runtime dependencies

| Component | License | Source |
| --- | --- | --- |
| sherpa-onnx (Android AAR, fetched by `tools/bootstrap.sh`) | Apache-2.0 | https://github.com/k2-fsa/sherpa-onnx |
| ONNX Runtime (inside the sherpa-onnx AAR) | MIT | https://github.com/microsoft/onnxruntime |
| llama.cpp (vendored by `tools/bootstrap.sh`, not committed) | MIT | https://github.com/ggml-org/llama.cpp |
| KleidiAI (vendored by `tools/bootstrap.sh`, not committed) | Apache-2.0 | https://github.com/ARM-software/kleidiai |
| AndroidX Core / Lifecycle / Activity / DataStore | Apache-2.0 | https://developer.android.com/jetpack |
| Jetpack Compose / Material 3 | Apache-2.0 | https://developer.android.com/compose |
| Kotlin standard library / kotlinx.coroutines | Apache-2.0 | https://kotlinlang.org |

## Bundled assets

| Asset | License | Source |
| --- | --- | --- |
| Silero VAD (`app/src/main/assets/vad/silero_vad.onnx`) | MIT | https://github.com/snakers4/silero-vad |

## Downloaded models

The ASR, TTS, and LLM weights are **not** bundled in official APKs and are not
committed to this repository. The app downloads them after an explicit user
action from `hf-mirror.com`; `app/src/main/assets/model-manifest.json` pins the
size and SHA-256 of every file. Each model keeps the license of its upstream
release.

| Model | License | Source |
| --- | --- | --- |
| SenseVoice-Small int8 (ASR) | See upstream model card (`license: other`) | https://huggingface.co/FunAudioLLM/SenseVoiceSmall |
| Kokoro-82M multi-lang v1_1 int8 (TTS) | Apache-2.0 (upstream Kokoro-82M-v1.1-zh) | https://huggingface.co/hexgrad/Kokoro-82M-v1.1-zh |
| Qwen3-0.6B Q4_0 (LLM) | Apache-2.0 | https://huggingface.co/Qwen/Qwen3-0.6B |

The sherpa-onnx conversions are hosted under
`csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17` and
`csukuangfj/kokoro-int8-multi-lang-v1_1`. See
`framework/docs/PROJECT-000/05-risk-and-gates.md` for the supply-chain register.

## Notes

- `LICENSES/MIT.txt` covers the project code, llama.cpp, ONNX Runtime, and
  Silero VAD.
- `LICENSES/Apache-2.0.txt` covers sherpa-onnx, KleidiAI, AndroidX, Compose,
  and Kotlin.
