# ADR-004 — sherpa-onnx 采用官方预编译 AAR

| 项 | 值 |
|---|---|
| 状态 | **ACCEPTED** |
| 日期 | 2026-10-17 |
| 冻结面 | F-06（语音运行时） |
| 签署 | ARCH-001 ✔ / SEC-001 ✔ |

## 背景

语音栈需要同时提供离线 ASR 与离线 TTS。可选运行时包括：sherpa-onnx、whisper.cpp、
直接使用 ONNX Runtime Java API 自研推理。

本机无法访问 HuggingFace，而 sherpa-onnx 的模型索引文档主要指向 HF，
这构成一次严重误导——**实际所需资产绝大多数托管在 GitHub Releases**，
而 GitHub Releases 在本机直连可达（`release-assets.githubusercontent.com` 未被封锁）。

## 决策（冻结条款）

- **F-06 语音运行时**：
  1. 语音运行时固定为 **sherpa-onnx**，以**官方预编译 Android AAR** 引入，
     版本 pin 到 `1.13.8`。**不自行编译 sherpa-onnx**。
  2. 语音模型由应用运行时从磁盘加载，**不打包进 APK**（APK 体积与许可双重约束）。
  3. ASR / TTS 必须封装在 `AsrEngine` / `TtsEngine` 接口之后，
     禁止业务层直接触碰 sherpa-onnx API。
  4. 选定的模型组合为基线：
     - ASR：`sherpa-onnx-zipformer-ctc-small-zh-int8-2025-07-16`（59MB，中文流式）
     - TTS：`kokoro-multi-lang-v1_0`（中英，53 音色）
     其余模型为可选档位，见 ADR-007。

## 理由

1. 预编译 AAR 省掉一整套 NDK 编译链与 onnxruntime 静态链接调试，
   将原生编译面从 2 个仓库收敛到 1 个（仅 llama.cpp）。
2. 接口抽象是保住可替换性的唯一手段：用户已明确否决系统 TTS，
   但未来仍可能需要更换神经引擎，抽象成本远低于更换成本。

## 替代方案（被拒）

| 方案 | 拒绝原因 |
|---|---|
| **安全捷径 G**：直接调用 sherpa-onnx 的 Kotlin API，不做接口抽象 | 换引擎 = 重写整个语音管道；用户明确否决系统 TTS 说明引擎可变性是真实风险 |
| **安全捷径 H**：自研 ONNX Runtime 推理（VITS/Whisper 解码环） | 工作量以月计，且解码环正确性（KV cache、beam、tokenizer）极易出错 |
| whisper.cpp 做 ASR + sherpa 做 TTS | 两套 ggml 栈重复；且 whisper 模型同样在 HF |
| 自行编译 sherpa-onnx | 需自行解决 onnxruntime Android 预编译依赖，收益为零 |

## 影响

- AAR 约 47.8MB，包含 `arm64-v8a` / `armeabi-v7a` / `x86` / `x86_64`。
- 与 llama.cpp 共存需注意 `libonnxruntime.so` 的打包唯一性（门禁 G-00-004）。
- 模型资产与引擎版本强绑定，升级引擎需回归全部语音门禁。

## 冻结与验证

- 门禁 `G-00-003`：AAR 引入后 ABI 与 `libonnxruntime.so` 无重复打包。
- 门禁 `G-03-001`：中文 ASR 对固定测试音频输出正确文本。
- 门禁 `G-03-002`：中/英各合成 1 条 24kHz WAV，采样点非零。

## 关联

ADR-005、ADR-006、ADR-007