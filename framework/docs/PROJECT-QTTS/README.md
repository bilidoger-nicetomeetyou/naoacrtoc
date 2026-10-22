# PROJECT-QTTS — v1.1 多语言语音引擎（Qwen3-TTS）

状态：**RESEARCH**（v1.0 已 tag；本文档为 v1.1 立项侦察，不含 ADR 决策）

> **现役 LLM 声明**：跑量现役 = `Qwen3-0.6B-Q4_K_M.gguf`（r5 系定装，07-llm §9 现役面）；
> 本文的 Qwen3-TTS 为 v1.1 TTS 方向侦察，不改变现役 sherpa VITS/Kokoro TTS 形态。

## 0. 一句话

以 **Qwen/Qwen3-TTS 家族**（10 语种 zh/en/ja/ko/de/fr/ru/pt/es/it，Apache-2.0）
替换现 sherpa-onnx VITS TTS，实现中英日等**多语言离线语音输出**；
llama.cpp（talker）+ ONNX Runtime（codec）双栈流水线；**TTS 换成后 ASR/VAD 不动**（sherpa 保留）。

## 1. 目标与对象模型（官方 collection，六个成员）

| 成员 | 角色 | 参数 | 地址（ModelScope 官方同步） |
|---|---|---|---|
| 12Hz-0.6B-Base | **talker**（文本→codec 码流；声音克隆 ICL） | 0.9B | `Qwen/Qwen3-TTS-12Hz-0.6B-Base`（safetensors 1.83GB fp32） |
| 12Hz-1.7B-Base | 同上大杯（质量↑） | 2B | `Qwen/Qwen3-TTS-12Hz-1.7B-Base` |
| 12Hz-0.6B/1.7B-CustomVoice | 预设音色指令控制 | 0.9/2B | 官方同步 |
| 12Hz-1.7B-VoiceDesign | 声音描述生成音色 | 2B | 官方同步 |
| **Tokenizer-12Hz** | **codec**：编码(参考音频→码)/解码(codec 码→PCM) | 0.2B | `Qwen/Qwen3-TTS-Tokenizer-12Hz` |

- HF collection：hf-mirror.com/collections/Qwen/qwen3-tts（用户指定；经本机实测可直连——AGENTS 环境事实表需更新）
- license Apache-2.0（含社区转换 HaujetZhao/Qwen3-TTS-GGUF = MIT）
- 流式：官方声明支持 streaming speech generation（talker 逐块吐 codec 码 → codec 解码随播——与现 Pipeline 的句级 TTS 语义同构）

## 2. 管线与 Android 落法

```
text ─→ talker LLM（GGUF→llama.cpp，MROPE 双嵌入）→ codec 码 12Hz ─→ Tokenizer-Decoder（ONNX）→ PCM 16k
```

落法（2026-10-21 侦察更新——**路 A 已破产级简化**，见 01-scouting.md 关键未决#1）：
- **路 A′（纯 llama.cpp）**：vendored b11681 已内含 Qwen3TTS 模型实现 + `tools/tts`
  （llama-tts，PR #26254）端到端管线：`--tts-lang` 十语种、`--tts-speaker-file` 克隆、
  直接吐 wav（codec 在 llama.cpp 内部解码）；官方 `ggml-org/*-GGUF` 转换现成。
  **Android 集成 = JNI 并入 `mtmd` target + tools/tts 内核库化**，
  无新增第三方依赖——首选。
- **路 B（纯 ONNX Runtime）**：降为备选（onnx-community 全组件导出；若 llama-tts
  内核在手机 CPU 结果不达标再评估）。

## 3. 体积与内存预算（粗估）

| 量化 | talker | codec(dec) | predictor | 免 speaker-equiv 总计 |
|---|---|---|---|---|
| 0.6B int8 | ~448MB×2(prefill/decode 分片) | 221MB | 111MB | **~1.1GB** |
| 0.6B Q4 GGUF | ~350-450MB | 221MB | ~110MB | ~0.7-0.8GB |
| 1.7B Q4 | ~1.1GB | 同上 | 同上 | ~1.5GB |

与现 LLM（用户自选 Qwen3-0.6B ~0.4GB / 内置 LFM 0.23GB）/ ASR / VAD 共存峰值 —— 设备物理内存/可用 RSS 溢出风险=P0 必测。

## 4. 最大风险（P1 一票裁决项）

**RTF（合成实时率）**：12Hz codec + talker 0.6B Q4 → 12 tokens/s 的 CPU 供给在 OnePlus 5T（SDM845，无 NPU）上是否达成 <1，PC spike 数据无法外推手机 CPU；
**P1 spike 不成就回退**（备选：sherpa 现行 VITS zh 保留 + 补 en 多说话人 zipformer——多语言目标的多语言折衷）。

## 5. 获取通道（构建期冻结面合规）

- **主**：ModelScope（本机实测 **9.7MB/s**；官方 README 大陆推荐；现有 tools/fetch-models.sh 模式即其格式）
- **备**：hf-mirror.com（本机实测 config.json 4494B/1.27s 200 OK——**环境事实表更新：HF 镜像现可达**；HF 原站依然禁引）
- ADR-005 冻结面：未破坏（禁 HF 原站策略原样；镜像可用性作为事实表条目，不作进程依赖）

## 6. 阶段与裁决点

- **P0-PRE**（PC spike，2026-10 方案→**已完成**）：本机构建 vendored `llama-tts`
  + `ggml-org/1.7B-Q4_K_M`（1.04GB）+ mmproj-Q8_0（446MB，音频全栈含 spkenc/wavegen）
  ——**中文合成一次通过，RTF 0.42，Max RSS 7.66GB（P1 警报项）**，详见 01-scouting.md。
- **P1-DEV**（手机 CPU 实测 RTF/内存/流式分片延迟）：RTF<1 才转 P2；≥1.2 直接立项回退案。
- **P2-INT**：管线接入 ConversatEngine（sayText 换路；句级切分保留;VoicePlayer 不动）；ADR-004 修订/替代（sherpa TTS→Qwen3-TTS，ASR/VAD 保留）；G-XX 门禁（多语种合成 CER/首包延迟）。
- **P3-GA**：v1.1 tag。

## 7. 冻结面影响预案（初始列示、签发在 ADR）

| 面 | 现状 | v1.1 变更 |
|---|---|---|
| F-02（禁系统 TTS/ASR） | 冻结 | **不触碰**（Qwen3-TTS 仍是离线引擎） |
| ADR-004（sherpa-onnx AAR）：脚本运行 | ACCEPTED | **需 SUPERSEDED/修订**（TTS 部件替换；ASR/VAD 保留） |
| ADR-005（依赖源） | ACCEPTED | 增补 hf-mirror 备用通道记录（不改禁令） |
| ADR-003（llama.cpp vendored，ADR-014 已升 b11681） | ACCEPTED | **无需变更**——b11681 原生含 Qwen3TTS + tools/tts |

## 8. 中间补口（2026-10-21，先行交付）：中英混合链路已通电

- 输入：sherpa zipformer zh-en transducer（默认「识别语言=multi」，缺件回落 zh 档）
- 输出：SherpaKokoroTtsEngine × kokoro-multi-lang-v1_1（103 音色 zh-en，24kHz，int8）
- 真机全链实证（自检注音 + petsay 双语回合 + chat_history 逐字取证）见 **02-zhen-voice.md**；
  含：真假中英转写对照表、sid 路由表（v1_1）、RTF 表、以及「0.6B×官方 Q8 mmproj」勘误（不兼容实证）。
