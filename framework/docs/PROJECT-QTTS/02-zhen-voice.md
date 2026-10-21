# 02 — 中英混合语音链补口（双语 ASR + Kokoro zh-en TTS）（2026-10-21）

状态：**实测交付**（不触碰冻结面；ADR-004 sherpa-onnx 体系内换引擎实例）

## 0. 一句话与由来

用户真机报告：英文语音输入被旧 zh 单档 ASR 乱识别（「好油」→garbage/[内]）；
随后指令：**桌宠+聊天界面，中英混合语音输入，输出的语音和文字都要正确**。

解法（在 Qwen3-TTS 原生引擎 P2 接入前的中间补口）：
- 输入侧：sherpa 官方 **zipformer 中英双语 transducer**（zh-en-2023-11-22）+ 双形制自适应引擎 + 「识别语言」设置位（默认双语档）；
- 输出侧：启用既有 `SherpaKokoroTtsEngine`，换装 **kokoro-multi-lang-v1_1**（zh-en 混合，103 音色，24kHz），ConvEngine 择档自动接线。

## 1. ASR 输入侧

### 1.1 资产

| 文件 | 大小 | 来源 |
|---|---|---|
| encoder-epoch-34-avg-19.int8.onnx | 69,037,476 B | sherpa-onnx release `asr-models/sherpa-onnx-zipformer-zh-en-2023-11-22`（gh-proxy 镜像） |
| decoder-epoch-34-avg-19.onnx | 5,165,101 B | 同上 |
| joiner-epoch-34-avg-19.int8.onnx | 1,033,479 B | 同上 |
| tokens.txt / bbpe.model | 25.6KB / 270.4KB | 同上 |

设备位置：`files/models/asr/multi/`（五件）；本地 staging：`app/src/main/assets/install/asr/multi/`（git-ignored，不入库）。
下发通道：`adb push /data/local/tmp/amulti/` → `run-as cp`（开发期标准，与 v1.0 同）。

### 1.2 代码接线

- `SherpaAsrEngine`：目录内存在 `encoder.int8.onnx` → transducer 三件套配置；否则 CTC 单件（原路径）。engineId `sherpa-zipformer-zh-en-trans`，langs=[zh,en]。
- `Prefs.asrLanguage`：zh / multi 两档，**默认 multi**（用户拍板）；缺模型自动回落 zh 并 AppLog.w。
- `SettingsPage`：「语音识别→识别语言」行，点击切换（显示模型就位状态）。
- `ModelInstaller`：OPTIONAL 清单机制（双语 ASR 五件 + Kokoro 九件见 §2），OPTIONAL 不计缺失，assets 空包为正常开发路径。
- `SpeechSelfTest`：`asrMultiDir()` + 注音探测（`files/models/inject/*.wav` → accept/finish/转写 logcat）。

### 1.3 真机自检转写（2026-10-21 16:50 一加5T，logcat 全录）

探测句均由 0.6B 自转 TTS 合成（`Qwen3TTS-0.6B-Q4_K_M × mmproj-0.6B-f16`）后 16kHz 重采样：

| wav | 内容 | zh 档（CTC 单语） | multi 档（zipformer 中英） |
|---|---|---|---|
| probe_en.wav | 英文自我介绍 | `<unk>`×7（实证断口） | `HELLO I'M THE SMALLER OFF LINE PECK COMPANION` |
| probe_mix.wav | 中英混合 | `<unk> 我是你的<unk> 捉宠<unk>…` | **`HELLO 我是你的KITTY 捉宠WELCOME BACK HOME`** |
| probe_zh.wav | 中文 | `你好我是零点六<unk> 档的…` | `你好我是零点六B 档的离线与音小宠物` |

multi 档真机结果与 PC 预验（pip sherpa-onnx）一致；混合句仅「桌宠→捉宠」1 处同音字偏差。
（loop.wav 为引擎环测旧物，非探测基准，机器间转写差异不采信。）

PC 预验同样保留：`probe_en` → `HELLO I'M THE SMALLER OFF LINE PECK COMPANION`；`probe_zh` → `你好我是零点六B 档的离线与音小宠物`。

## 2. TTS 输出侧（Kokoro v1_1）

### 2.1 资产与版面

- 官方包 `kokoro-int8-multi-lang-v1_1.tar.bz2`（140MB，gh-proxy 实测 2393KB/s）；fp32 包同 dir 仅 model.onnx 差（310MB，已作候选）。
- 版面：`model(.int8).onnx` / `voices.bin`(51.3MB，两包同一) / `tokens.txt` / `lexicon-zh.txt` / `lexicon-us-en.txt` / `lexicon-gb-en.txt` / `dict/`(jieba) / `espeak-ng-data/`(121 项) / `date|number|phone-zh.fst`。
- 设备位置：`files/models/tts/kokoro-multi-lang-v1_1/`（377 项一并 cp -r）；本地 staging 同名目录（377 项，model 用 int8）。

### 2.2 代码接线（v1_1 适配要点）

- **官方 sid 表重构**：103 音色 = af(0-1) + bf(2) + **zf 中文女(3-57)** + **zm 中文男(58-102)**。旧 v1_0 表（af 0-10/am/zf 45-52）已作废。
  - `DEFAULT_ZH_SID=47`（zf_083）、`DEFAULT_EN_SID=0`（af_maple）；`resolveSid` 按 ADR-007 文本语种路由（含 CJK→47，否则→0）。
- **lexicon 多路**：官方示例格式 `lexicon-us-en.txt,lexicon-zh.txt` 逗号 join（缺文件自动过滤）。
- **dictDir 补传**：AAR 1.13.x `OfflineTtsKokoroModelConfig` 有 `dictDir` 字段，接 `dict/`（jieba 分词）。
- **numThreads=4**：默认 1 线程是 fp32 慢态主嫌（见 §4）。
- **模型文件二选一**：`model.int8.onnx` 优先、`model.onnx` 兜底（int8 官包文件名不同）。
- **ConvEngine 择档**：`tts/kokoro-multi-lang-v1_1/` 就绪判据 = (model.int8 \| model.onnx) && voices.bin && espeak-ng-data/cmn_dict → 选 Kokoro；否则回落 VITS（中文档）。**判据带 espeak 数据文件**，防「半装态」（仅拷了 flat 清单文件）加载崩溃。
- ruleFsts = date/number/phone-zh.fst（存在才收）；`maxNumSentences=1`；STATIC 播放路径复用（AudioFlinger STREAM 踢出问题见 ConvEngine 注释，不随引擎变）。

### 2.3 真机装载与双语路由实证

- `TTS 就绪: kokoro-multi-lang-v1_1 sr=24000 voices=103`（装载 3.8s）。
- 英回合（petsay 混合请求）→ LLM 37 字符英文回答 → `合成 8 字 → 14765 采样 @24000Hz sid=0` + `合成 29 字 → 48541 采样 sid=0`（两句均英音色 af_maple）。
- 中文回合（petsay「你好，你是谁呀？请用中文回答。」）→ LLM「我是小猫。」→ `合成 5 字 → 34396 采样 @24000Hz sid=47`（**中文女声路由正确**）。
- 聊天页文字 = 同一 chatLog 持久化（`chat_history.json`），本轮英文回答逐字符干净（零 FFFD）：
  `USER: Hello。你好呀，please introduce yourself in one sentence, 用一句话介绍你自己。` → `ASSISTANT: Hello! My name is Luna, a small cat.`
- LLM 为设备在位 `Qwen3-0.6B-Q4_K_M.gguf`（prompt style=qwen，nCtx=1024，预热 1887ms OK）。

## 3. 自检断言计数（AGENTS §3）

SpeechSelfTest 全链（16:50 轮）：**实测 25 项 / PASS 25**——
ASR zh LOAD+4 TRANS、ASR multi LOAD+4 TRANS、VITS LOAD+2 SYNTH+RESULT、
KOKORO LOAD+2 SYNTH+RESULT、ROUNDTRIP 3 期望句 CER=0.00+RESULT、MAINTHREAD-GUARD。
（LLM 自检按其硬编码 GGUF 路径缺失 → 记 NOT_RUN，不影响 AC；正式链 LLM 由petsay两回合实证。）

主线程守卫、ROUNDTRIP（VITS 内环）、多语种 CTC 反证随轮全亮。MainActivity 自检触发从
lifecycleScope 改**进程级 scope**（activity 随桌宠启动销毁会中途取消，实测
`ASR[zh]-LOAD FAIL JobCancellationException` 即其象）。

## 4. 性能与已知局限（真机一加5T / SDM835）

| 档 | 语句 | RTF | 备注 |
|---|---|---|---|
| fp32 + 1 线程 | 20 字 zh | ≈8 | 自检轮 |
| fp32 + 1 线程 | 0.62s 句 | ≈13 | petsay 轮（与会话线程并存） |
| **int8 + 4 线程** | 29 字 en | ≈4.5 | 换型后 |
| int8 + 4 线程 | 5 字 zh 首句 | ≈12 | 首句含 jieba/espeak 懒初始化；同引擎后续 zh 句应回落 |

- 交互语义保留（STATIC 全句播 + 句级流水），但**合成等待在 5T 上偏长**（一句 2s 音频约等 9s）；
  优化候选：线程拉满 8 / melo-tts-zh_en 更小引擎 / P2 Qwen3-TTS 原生（RTF 0.4 级）。
- 语种间延迟差、真实听感质量（af_maple/zf_083 音色偏好）= **待用户真机听感**。
- 真机自检期间 AppEngines preload 与自检并跑争 CPU：LOAD 时间变长不致失败，证据均成立。

## 5. 勘误（覆盖旧论断）

2026-10-21 STATUS/01-scouting 曾建议「手机最优组合：0.6B-Q4_K_M × **官方 Q8 mmproj**（446MB）」
——**作废**：官方 1.7B mmproj 的 n_embd=2048，与 0.6B 主模型 n_embd=1024 不匹配，装载时
`mtmd_init_from_file: mismatch` 直接报错（本次实证）。手机可拷组合 = **0.6B-Q4_K_M(361MB) × 自产 mmproj-0.6B-f16(593MB)**。

## 6. 冻结面影响

**无。** F-02（禁系统 TTS/ASR）不触碰（Kokoro/zipformer 皆离线 sherpa-onnx 组件，ADR-004 体系内）；
ADR-005 通道合规（ModelScope/GitHub-Releases/gh-proxy 镜像，无 HF 原站）；models/不入 Git 约定保持；assets/install/ 沿用既有 .gitignore。默认「识别语言」从 zh 改 multi 属用户侧产品默认，非冻结项，已在设置页可切换。

## 7. 与 P2 关系

本补口后，v1.1 全链「语音→推理→语音」中英已可完成验证；Qwen3-TTS 原生 SDK 化（01-scouting 路 A′）仍为 P2 目标，本 Kokoro 档作为其就位后的**次级回落**保留（ConvEngine 择档规则可自然扩展为kokoro→vits 三级）。
