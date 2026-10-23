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
| `sherpa-vits-zh-aishell3` | 8k | 174 | **0.39** | ✅ 保底（路由 #2；能力=[zh]） |
| `sherpa-kokoro-multilang-v1_1` | 24k | 103 | deb 侧 ~4-5（真机待评） | ✅ **默认 TTS**（ADR-016 路由 #1；能力=[zh,en]；cmn_dict 资产自愈 D-ROUTE-01 收口） |
| `sherpa-kokoro-multilang-v1_0` | 24k | 54 | **7.66** | ❌ 降级路由外（v1_1 双语主档 D-ASR-01 起现役） |
| `sherpa-supertonic-int8` | 44.1k | 10 | 1.02（PC bench） | ⬜ 路由 #3 注册占位（能力=[en,ko,es,pt,fr] 如实官方表；assets 无资产→判据 fail 自然落空；补资产即启用，零代码变更） |
| `sherpa-zipformer-zh-en-trans` | 16k | — | —（ASR RTF 未实测，PerfProbe 已改指 multi 待 perf 轮；注入实测 asrMs 2105-2520ms / warm 288ms @1.6s 音频，r9/D-ASR-01 复证） | ✅ **唯一 ASR**（D-ASR-01：zh-CTC 主档退役删除，无回落） |

> **ADR-016（D-ROUTE-01，2026-10-23）**：TTS 择档走可解释路由表（判据×能力×音色）。
> 引擎能力=代码内如实声明（`TtsEngine.supportedLanguages`/`nativeSampleRate`），
> 每候选判据/能力判定逐步 log；择档语义=全覆盖命中→降拣+无声警示→全 fail 显式失败。
> sid 语义内聚路由表（`entry.sidFor`：Kokoro zh=47/en=0、VITS zh=0、Supertonic en=0）。
> 新引擎三步接入：实现接口+声明能力+插 TtsEntry。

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

## 已实测的两项延迟优化（真机骁龙835）

| 优化 | 效果 | 实现 |
|---|---|---|
| **流式合成**（`generateWithCallback`） | 首字延迟 3592ms → **1050ms**（降 70%，3.4×） | `StreamingSynthesizer` |
| **句级流水线**（生成与合成重叠） | 3 句首句完成 8393ms → **1382ms**（降 84%，6×）；全量 8393ms → 3775ms | `VoicePipeline` 的 `ttsQueue` |

> 句级流水线的收益**与模型是否输出多句无关**：小模型常常只说一句，
> 但一旦有多句，串行等待会让首字延迟叠加全部合成时间。
> 这是桌面宠物体感延迟的**主要来源**，比模型本身更值得优化。

**实现要点**：LLM 的 token 回调是**非挂起**的（同步 JNI），
不能在里面 `await` TTS。正确做法是回调只**入队**，
由独立的 TTS 线程消费队列 —— 这正是 `VoicePipeline.ttsQueue` 的设计。
在回调里 `runBlocking { tts.synthesize() }` 会阻塞 LLM 线程，
把流水线退化回串行（实测会拖慢整体）。

## JNI 陷阱（sherpa 流式回调）

`generateWithCallback` 的回调签名是 `([F)Ljava/lang/Integer;`。
必须传**具名类**（`AudioChunkCallback`）：
Kotlin 的 lambda 会编译成 `ExternalSyntheticLambda0`，
JNI 反射按类名查找会失败 → `NoSuchMethodError` 直接 abort 进程。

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

## ⚠ VAD 判据：必须用「相对底噪」，不能用「自适应基底 × 倍数」

**实测失效数据**（VadTiming 探针，一加5T / MIC / 16k / 20s）：

```
判定为语音 = 998/1000 帧 = 99.8%
RMS 分位: p5=175  p20=214(底噪)  p50=293(说话)  p95=1748
最长静音段 = 40ms
时间线: ..############  （仅最前 2 秒判静音）
```

**症状**：录音**恒定跑满 20 秒硬上限**（实测时长精确等于 19.88s），
用户说完还要干等十几秒，ASR 拿到一大段含大量静音的音频。

**失效机理**：旧实现只在 `!speech` 时用 `alpha=0.005` 更新基底。
一旦进入语音态，基底**冻结在起音前的低值**，而阈值恒为 `baseline × 2`。
本机底噪 214 / 人声中位数 293 —— **仅差 1.37 倍**，
底噪本身就能越过 `baseline×2`，于是永远判为语音。

**正确判据**（已重写 `EnergyVad`）：

1. 基底用**中位数**估计（均值会被长段语音拉高，那正是失效根源）
2. 语音判据：`rms > max(基底 × 1.8, 基底 + 120, 60)`
3. 语音帧也进历史窗口（用中位数后不会显著抬高底噪）
4. 窗口内语音占比 > 70% 时重置基底（防污染）

**重写后实测**：

```
判定为语音 = 31.0%（原 99.8%）
最长静音段 = 2120ms（原 40ms）
录音时长   = 4.18s（原恒定 19.88s）
时间线: #####……####……   正常交替
```

## 尾部静音不可切掉

判定「说完」后**还要再录 400ms** 尾部静音再停（`TAIL_SILENCE_MS`）。
zipformer 需要尾部静音确定句子边界，一刀切掉会让最后一个字被截断。

## 探针先行

`VadTiming`（`--ez vadtiming true`）输出语音占比 / **最长静音段** / 每秒时间线。
**最长静音段 ≥1500ms** 才是 VAD 可用的判据 —— 这个指标比「语音占比」更能说明问题。

`AcousticLoopback`（`--ez loopback true`）让手机自播自录，
可在**不依赖真人说话**的前提下验证「VAD 切分 + ASR 识别」整条链路。
真人说话的音量/时机不可控，回环测试的输入是完全已知的。


## ⚠ AudioTrack 属性红线：CONTENT_TYPE_SPEECH 在 OnePlus 上会走 DIRECT 输出并丢音

**实测证据链**（2026-10-19，一加5T）：

1. `CONTENT_TYPE_SPEECH + USAGE_MEDIA` 的 AudioTrack 在 audio_flinger 中
   出现 **8kHz type=1 (DIRECT) 输出线程**（AudioOut_F5/FD/105…），其中数条
   `Output device: 0 (AUDIO_DEVICE_NONE)` —— 音频直接被丢弃，
   还伴随 `AudioSystem-JNI: setParameters: -1`。
   同属性轨道落在 AudioFlinger 轨道历史里 G dB = **-inf**（无声）。
   改为 `CONTENT_TYPE_MUSIC` 后落在主 48kHz MIXER 线程、
   `device: SPEAKER`、G dB = **-20**（可闻），不再创建 DIRECT。

2. 「有时清晰有时无声」的竞态就是它：DIRECT 输出的 device 解析不保证，
   落到 SPEAKER 线程就响，落到 NONE 线程就哑。
   **剩余排查时，看 `dumpsys media.audio_flinger` 的轨道历史（AT::add/-inf）最直接。**

3. 声学验证必须用**生产者栈**回环：`AcousticLoopback` 已改为
   `VoicePlayer.beginStream(SR)+write`（与 ConversationEngine 同一构建器），
   前台/后台（HOME）两种姿势都 PASS（麦克风拾到 peak≈22000，ASR 逐字）。
   自建 AudioTrack 的回环再 PASS 也不能证明生产路径出声。

## 「任何写入成功 ≠ 有声」的完整教训

- AudioFlinger 接帧、播放头前进、playState=PLAYING 都可能发生而听不到
  （-inf 增益 / device NONE 路由）。唯一可证标准是**麦克风拾到回放**。
- `finishTrack` 修过的 bug：等的是 `bufferSizeInFrames` 而非实际写入帧数，
  永远等不到 → 每轮空等 20s 超时后 stop()，可能截断尾部。
  已改为等 `playedFrames` 并输出播放头日志。
- 播放链路必须有日志（开始播放/写入返回值/播放头/收尾），
  否则现场问题无从判断到哪一环。

## Debug 注入入口（不依赖真人/环境）

```bash
# 文本驱动生产会话（真实 PetService 引擎 + 真实悬浮窗 + 真实播放路径）
adb shell am start -n com.naoacrtoc.app/.MainActivity --ez pet_autostart true --es petsay "你好呀"
```
`ConversationEngine.startWithText` 跳过录音/ASR 直接进 LLM→TTS→播放，
`PetService` 的注入探针会等预加载完成再跑。


## 播放终极结论（2026-10-19）：TTS 一律 STATIC 全句播放，流式首播在本机不可靠

**OnePlus 5T AudioFlinger 实测**：AudioTrack `start()` 后 ~1.0s 若播放头仍为 0，
flinger 会把该轨道踢出活跃列表：
```
AudioFlinger: BUFFER TIMEOUT: remove(N) from active list on thread AudioOut_1D
APM_AudioPolicyManager: stopOutput() ...
```
- 该轨道此后**永远无声**（写入成功、playState=PLAYING、head=0 直到 20s 超时）。
- 生产姿势（app 后台 + 悬浮窗）下停滞率实测 ~100%；前台探针路径 ~30%。
- 与 CONTIONT_TYPE/采样率无关（8k/16k、MUSIC/SPEECH 均复现）。
- 未解开的 OEM 内部混杂（VR mode / deep-buffer 路由时序），放弃流式首播。

**现行方案**（ConversationEngine.synthesizeAndPlay）：
1. StreamingSynthesizer 全句合成（回调只是收集 16k 上采样 PCM）
2. `player.play(merged, 16000)`（MODE_STATIC：先写满缓冲再 start）
3. `delay(时长)` 后 stop —— 取消安全（delay 是协作式的，barge-in 可中断）

**回环验证链**（必须 MIC 拾到才算数，其它证据一律不算）：
- AcousticLoopback 已改为走 `player.play`（STATIC）路径；
  前台/后台（HOME）均 PASS（peak≈22000，逐字识别）。
- 生产注入 ×4：`TTS 合成完成: n样本 @16000 → 回答`，全部正常出声。
- G-10-001..006 回归 PASS。

**代码要点**
- `VoicePlayer.beginStream` 不再内部 `play()`（空轨道 start 是 BUFFER TIMEOUT 诱因），
  改为数据写入后 `kick()`（城市间保留给探针用）。
- 流式探测断言（保留在 finishTrack 里删除前的日志）：播放头/写入返回值/收尾。
- `PcmResample`（core/util）：VITS 8k → 16k，绕开 8kHz DIRECT 线程匹配
  （AUDIO_DEVICE_NONE DIRECT 线程会把 8k 轨道黑掉）。

**探针注册**（全部 BuildConfig.DEBUG）：
```bash
adb shell am start -n com.naoacrtoc.app/.MainActivity --ez pet_autostart true --es petsay "文本"
# 注意：必须冷启动（force-stop 后 am start）。对已运行 Activity 的 am start
# 只会 onNewIntent，探针代码在 onCreate 读 intent，不会触发。
```
