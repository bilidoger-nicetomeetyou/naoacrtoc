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

## 音频格式（不要改）

| 环节 | 采样率 | 位深 | 声道 |
|---|---|---|---|
| 录音 → VAD → ASR | 16kHz | 16bit | 单声道 |
| TTS 输出 → AudioTrack | **24kHz** | 16bit | 单声道 |

Kokoro 输出固定 24kHz。**不要**把 AudioTrack 硬编码成 16k，否则会变调。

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