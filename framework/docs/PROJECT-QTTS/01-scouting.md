# 01 — 侦察实录（2026-10-21，OnePlus 5T 宿主开发机实链）

## 通道实测

| 通道 | 端点 | 实测 |
|---|---|---|
| hf-mirror.com | `/Qwen/Qwen3-TTS-12Hz-0.6B-Base/resolve/main/config.json` | **307→200，4494B / 1.27s**；config 确认架构 `Qwen3TTSForConditionalGeneration` |
| ModelScope API | `/api/v1/models/Qwen/Qwen3-TTS-12Hz-0.6B-Base/repo/files` | **200 / 0.32s**；files：`model.safetensors 1829.3MB`、tokenizer/config 齐全 |
| ModelScope 大流 | `resolve/master/model.safetensors`（range 20MB） | **200 / 9.7MB/s**（206 partial） |
| ModelScope Tokenizer | `/api/v1/models/Qwen/Qwen3-TTS-Tokenizer-12Hz/repo/files` | **200**（官方同步存在） |

结论：**ModelScope=主通道（9.7MB/s 与历史 14MB/s 同级）、hf-mirror=可用备路**。
AGENTS.md §8「hf-mirror 失败」为历史事实，已过时（本文档为据，环境事实表由 ARCH 决定更新）。

## P0 进行中实情（2026-10-21 螺旋记录）

- **构建**：vendored 源码本机 `cmake --target llama-tts` 一次通过（-B 在第三方树外）；
  链接 `llama common mtmd` ✓（tools/tts/CMakeLists.txt 实证）
- **资产实证**（GGUF 头直读）：
  - `ggml-org/Qwen3-TTS-12Hz-1.7B-Base-GGUF` 现存 Q4_K_M（**1,035,965,280B**）/Q8_0/bf16；
    **0.6B 无官方 GGUF**，且 vendored `convert_hf_to_gguf.py` 无 qwen3tts 架构（自转受限），
    1.7B-Q4_K_M 为当前唯一现成档
  - **mmproj-Q8_0（446,422,912B，size_label 308M）= 音频全栈**：`clip.audio.projector_type=qwen3tts_spkenc`
    （说话人编码）+ `a.gen.wav.*`（wav 量化/DAC/上采样）——**codec/wavegen 确在 llama.cpp 内部**，
    无需 ORT，路线 A′ 铁证
- **下载勘误（自纠 2026-10-21）**：先前「fetch.sh 单流截断假成功」系 **MiB 误读**（
  `ls --block-size=M` 的 988/426=MiB 恰为两文件字节总长 1035965280B/446422912B
  的 MiB 整值，head 实读 magic/KV/张量名完整）——fetch.sh 单流兜底对该 CDN 链**有效**，无截断；
  专用分片器 pfetch（逐片精确 size + 终态大小/魔数复核）保留为强化校验层，教训改为：
  **ls 块单位输出禁止按字节解读**，资产终检以「字节数 == 声明总长 + magic」双承认
- 冒烟结果（2026-10-21 实测，桌面 12 线程）：
  - `--tts-lang zh` **一次通过**：3.20s 汉语 WAV（24kHz，153,644B）——Base 无 speaker 也有默认音色
  - **RTF ≈ 0.42**（audio time = 0.42x process time；frames 40 @ 12Hz = 3.3s 音频；
    frames/s 10.39）
  - **Max RSS 8,034,248KB ≈ 7.66GB（警报）**：含 mmap 驻留与音频栈激活缓冲；
    桌面撑住，但 5T（6/8GB）物理线 + SD845 算力双重紧张 → **P1 手机复测为
    一票裁决实锤项**；粗算 SD845 RTF 3-6（远超 1 红线），离定论还差实测
    （embedding override / init_audio experimental 两行为实情已录）
  - 产物：/tmp/opencode/qttts-spike/out_nospeaker.wav（留档听感用）

## 社区生态（llama.cpp 路线的现实性证据）

- `HaujetZhao/Qwen3-TTS-GGUF`：**runtime 包（MIT）** `qwen3_tts_gguf`——说明 llama.cpp 已经能载 talker（社区已跑通 PC llama.cpp + onnxruntime 全 CPU 合成）。
- `Solidaxel/Qwen3-TTS-GGUF`（重分发）：~1.5GB（1.7B）=["llama.cpp + ONNX Runtime；No PyTorch required"]（原话）。
- ONNX 组件分片（0.6B int8 实录，自 sivasub987 量化说明）：
  codec_embed 3.1MB / speaker_encoder 9.3MB / code_predictor_embed 31MB / code_predictor 111MB /
  tokenizer12hz_encode 76MB / **tokenizer12hz_decode 221MB** / text_project 317MB（多分片，talker prefill/decode 各 448MB）。
- `onnx-community/Qwen3-TTS-12Hz-1.7B-Base`：纯 ORT 路线 talker（Olive 导出；MROPE+双嵌入不能 map 到 stock Qwen3）——**mobile 上若走路 B 需 ORT-mobile**。

## 语言与流式

- 语种（README onnx-community 记录）：zh en ja ko de fr ru pt es it——10 语。
- Streaming：官方 github 描述 supports streaming speech generation（CustomVoice 流式为核心用法的分支）；Base ICL 克隆模式合成延迟 promising（12Hz codec 帧率）。

## 关键未决（进入 P0 前必须落实）

1. ✅ **已闭合（2026-10-21 仓库实测）**：vendored llama.cpp **b11681** **原生支持 Qwen3TTS**，
   **P0 无需升级 vendored、无需 ADR-003 变更**：
   - `LLM_ARCH_QWEN3TTS`（llama-arch.h:168）+ 模型工厂 `llama_model_qwen3tts`（llama-model.cpp:121-122）
     + 完整模型实现 `src/models/qwen3tts.cpp`
   - **`tools/tts`（llama-tts，PR #26254）端到端原生管线**（README 实录）：
     `--tts-lang zh|en|de|it|pt|es|ja|ko|fr|ru`（十语种直接命中 v1.1 目标）、
     `--tts-speaker-file` 声音克隆（说话人经 libmtmd bitmap 编码）、`--output out.wav`
     —— **codec 解码已打通在 llama.cpp 内部**，官方示例直接 `-hf ggml-org/Qwen3-TTS-12Hz-1.7B-Base-GGUF`
   - 版本勘误：冻结记录「b6999」为归档旧值，ADR-014 已升 **b11681**
     （FROZEN-baseline.yaml:69 为准）；BUILD 角色文件的资产校验表待 ARCH 修订。
2. talker 的 prompt 模板/特殊 token（tts_bos=151672 / assistant / im_start|end 等已由 config.json 读到），ICL 克隆模式与 CustomVoice 模式的调度差异。
3. ORT-mobile AAR 引入对 APK 体积的影响（sherpa-onnx 已含 ORT 版本冲突要核——同为 onnxruntime-native，多版本共存风险）。
4. 5T 可用 RSS 峰值实测（现有 LFM/Qwen3 自选 + VITS + 新 TTS ~0.8GB；旧 LLM 可否与 TTS 错峰?）。

## 本轮不动的

- v1.0 代码零改动（探索产出的第三库资产不 pre-binding；P0 下载走 fetch-models 风格新脚本，走 ModelScope）。
