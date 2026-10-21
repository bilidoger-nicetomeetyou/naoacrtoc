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

## P0 扩增：十语种引擎矩阵（1.7B-Q4_K_M 与 mmproj 同栈，2026-10-21 实测全过）

| lang | 音频 | RTF | lang | 音频 | RTF |
|---|---|---|---|---|---|
| zh | 3.28s | 0.44 | pt | 4.00s | 0.47 |
| en | 3.36s | 0.44 | es | 2.80s | 0.41 |
| ja | 4.40s | 0.50 | it | 4.56s | 0.48 |
| ko | 4.80s | 0.51 | de | 2.88s | 0.41 |
| fr | 3.52s | 0.45 | ru | 3.68s | 0.46 |

- 全部 10/10 产出有效 WAV（134-230KB / frames 40-42 @12Hz）；RTF 窗带 0.41-0.51
- 引擎级多语言裁决：**纯 llama.cpp 路线语种全覆盖一枚旗标**（--tts-lang ISO 639-1）
- 全链（VAD→ASR→LLM→TTS→播放）多语闭环仍受限于 ASR=zh（v1.1 范围=TTS 多语，
  LLM 指令切换应答语言；ASR 多语=后续版本独立项，不在本次范围）

## App 侧全链多语言基线实测（v1.0，2026-10-21 真机）

- 注入（petsay）「请用英语简短介绍你自己」→ 全链运行：
  - **LLM 输出英文正常**：`Hi! My name is Luna, a small cat.`（乱码根修后多字节混排零 FFFD）
  - 落盘/回填/播放链全过（chat_history.json 干净、TTS 两段合成 ~0.4s）
  - **TTS 环节是唯一断点**：sherpa VITS-zh 对纯英文句子严重压废（3.5k+3.5k 样本
    ≈0.4s，而正常应 ≥2s——英文几乎读不出）
- 结论：**全链闭环的多语言缺口单点定性在 TTS**——VAD/ASR/LLM/记录/播放全健康；
  v1.1 换 Qwen3-TTS 是对症下药（不动其余模块），ADR-004 替代案依据增强- 留档：/tmp/opencode/qttts-spike/out_{zh,en,ja,ko,de,fr,ru,pt,es,it}.wav

## 0.6B 自转（用户指令）——准备工作实录

- ModelScope 官方 0.6B（composer 主通道）：config 全件 + vocab.json(2.78MB)/
  merges.txt(1.67MB) 修复重取 + model.safetensors（1,829,344,272B，分片下载
  逐片精确校验过；safetensors 头验证 OK。注：pfetch 魔数断言此文件非 GGUF
  ——按 safetensors 口径检验，属脚本适用面限制非资产问题）
- 上游 converting（github git 协议 sparse clone 成功；raw.githubusercontent 墙内超时，
  git 协议可用）：**official converters 支持 Qwen3TTS 完整双模型注册**——
  `Qwen3TTSTalkerModel`（主 GGUF）+ `Qwen3TTSSpeakerEncoderModel`（mmproj），
  conversion/qwen3tts.py + conversion/__init__ 双映射 ✓
- 依赖：gguf-py（仓库自带）; torch CPU 轮子安装中（pypi 主库可快直连；
  download.pytorch.org CPU 源 600s 超时未完 → 已转后台续装）
- 计划：talker→主 f16→llama-quantize Q4_K_M；话者/音频栈沿用 1.7B 官方 mmproj
  （0.6B/1.7B 共用 12Hz tokenizer 家族），除非官方 0.6B 内嵌栈差异证据出现
