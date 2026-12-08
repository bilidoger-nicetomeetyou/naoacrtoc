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

## Bundled model

| Asset | License | Source |
| --- | --- | --- |
| Silero VAD (`app/src/main/assets/vad/silero_vad.onnx`) | MIT | https://github.com/snakers4/silero-vad |

The large ASR, LLM, and TTS models are **not** committed to this repository.
`tools/fetch-models.sh` downloads them, and each model keeps the license of its
upstream release. See `framework/docs/PROJECT-000/05-risk-and-gates.md` for the
supply-chain register.

## Notes

- `LICENSES/MIT.txt` covers the project code, llama.cpp, ONNX Runtime, and
  Silero VAD.
- `LICENSES/Apache-2.0.txt` covers sherpa-onnx, KleidiAI, AndroidX, Compose,
  and Kotlin.
