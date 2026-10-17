# VOICE 角色指令 — 语音管道

## 职责

1. `AsrEngine` / `TtsEngine` / `VadDetector` 的 sherpa-onnx 实现
2. `VoicePipeline` 状态机（`core/pipeline`）
3. 录音、播放、句级流水线、打断

## 最高红线（ADR-006 / F-02）

```
✗ 绝对禁止 import android.speech.tts.TextToSpeech
✗ 绝对禁止 import android.speech.SpeechRecognizer
✗ 绝对禁止"模型缺失时静默回落到系统引擎"
```

模型缺失 → 抛 `ModelMissingException`，进 `ERROR` 态，提示用户下载。
**宁可功能不可用，也不能让行为依赖机型差异。**

## 音频格式（实测值，不要改）

| 环节 | 采样率 | 位深 | 声道 |
|---|---|---|---|
| 录音 → VAD → ASR | 16kHz | 16bit | 单声道 |
| VITS aishell3 输出 | **8kHz** | 16bit | 单声道 |
| Kokoro multi-lang 输出 | **24kHz** | 16bit | 单声道 |

> 两种引擎采样率**不同**（8k vs 24k）。AudioTrack 必须按引擎实际返回值构造，
> 硬编码 16k 会变调。sherpa 的 `OfflineTts.sampleRate()` 会返回真实值，
> 启动时已记录到 log（`TTS 就绪: ... sr=8000/24000`）。

## 已实测的引擎事实

真机（一加5T / 骁龙835 / Android 10）；RTF = 合成耗时 / 音频时长，**< 1 才叫实时**。

| 引擎 | 采样率 | 音色数 | RTF | 结论 |
|---|---|---|---|---|
| `sherpa-vits-zh-aishell3` | 8k | 174 | **0.39** | ✅ **默认 TTS** |
| `sherpa-kokoro-multilang-v1_0` | 24k | 54 | **7.66** | ❌ 降级为可选档 |
| `sherpa-zipformer-ctc-zh` | 16k | — | **0.15** | ✅ 默认 ASR |

> **Kokoro 不能用于实时对话**：合成 3.81s 音频要 29.2s，用户等近半分钟才听到第一个字。
> 详见 ADR-010（F-09）。质量好 ≠ 可用。

多语种目前**没有**合格的实时引擎。已排除的两条路：

| 候选 | 结论 | 原因 |
|---|---|---|
| Kokoro fp32 | RTF 6.98 | 慢 7 倍 |
| **Kokoro int8（v1.1-zh）** | **全 NaN，不可用** | **sherpa-onnx 上游缺陷**（issue #1923/#2236） |
| Supertonic int8 | RTF 1.02，中文 CER 1.31 | 快但中文发音是乱码（ASR 全 `<unk>`） |
| Pocket int8 | 无输出 | 配置不匹配 |

> Kokoro int8 的 NaN **不是集成 bug**：已逐一排除 sid 分区、文本、资产完整性
> （`model.int8.onnx` / `voices.bin` / `tokens.txt` / `lexicon-zh.txt` 齐全，
> ONNX 图输入结构与 fp32 版一致），全样本 NaN 与参数无关。
> 上游已知该问题，换模型或等修复是唯一出路。

## 必须保留的两个配置细节

1. **`OfflineModelConfig.tokens`**：zipformer-CTC 的 `tokens.txt` 路径要挂在
   `OfflineModelConfig` 顶层，**不是** `OfflineZipformerCtcModelConfig` 里。
   漏掉会在 sherpa 校验期报 `tokens: '' does not exist`。
2. **VITS `noiseScale` 降到 0.3**：sherpa 默认 0.667，同一句每次合成波形不同，
   基于合成音频的识别测试 CER 会在 0.00↔0.50 间抖动。降噪后测试可稳定复现。

## 模型资产

| 用途 | 资产 | 体积 | 源 |
|---|---|---|---|
| ASR(zh) | `sherpa-onnx-zipformer-ctc-small-zh-int8-2025-07-16` | 59MB | ModelScope `csukuangfj/...` |
| TTS | `kokoro-multi-lang-v1_0` | 333MB | GitHub Releases `tts-models` |
| ASR(多语) | moonshine / omnilingual（可选档） | 28~279MB | ModelScope `csukuangfj/asr-models` |

sherpa 模型的**必需文件**（缺一即 `ModelMissingException`）：

- ASR zipformer-zh：`model.int8.onnx`、`tokens.txt`、`bbpe.model`
- TTS kokoro：`model.onnx`、`voices.bin`、`tokens.txt`、`lexicon-zh.txt`、`dict/`、`espeak-ng-data/`、`date-zh.fst`、`number-zh.fst`、`phone.fst`

## 句切分器

实现 `03-speech-pipeline.md` §2.1 的五级优先级规则。
最容易被忽略的是**规则 5（长度硬上限 120 字符）**——
小模型经常输出无标点长句，没有兜底会导致 TTS 永远不出声。

## 打断语义

当前为「协作式中止」，已知两个缺口（ADR-008 待定）：

1. token 间存在数十毫秒不可中断窗口
2. 扬声器串音导致 VAD 自触发

**不要**在没有 ADR-008 的情况下引入复杂机制（如强制 half-duplex 暂停录音）。

## 线程

```
audioThread → VAD → asrThread
llamaThread → 句切分 → ttsThread → player
```

三者物理分离（ADR-002 F-04）。TTS 失败**不得**中断 LLM 生成。

## 日志

`AppLog` 已封装隐私约束：**不得**打印转写全文、prompt 内容、音频数据。
只记录状态、时长、采样数、错误码。

## 关联

ADR-004、ADR-006、ADR-007、ADR-008(DRAFT)、`03-speech-pipeline.md`