# 语音对话完整流程（E2E 工程手册）

> D-ROUTE-01/02 收口后的**现役全链路**：从进程启动到一轮语音问答的每一步——
> 模块映射、路由决策点、三大缓存位置、可判读 log 行现场、与目标架构图对照。
> 流水线内部语义契约（句级并行/线程编排/barge-in/音频格式）见
> [03-speech-pipeline.md](03-speech-pipeline.md)；本页是它的**上层串图手册**。
>
> 路由架构决策：[ADR-016](../adr/ADR-016-语音引擎可解释路由表.md)（TTS 路由表）、
> [ADR-017](../adr/ADR-017-路由中枢与三大高性能缓存.md)（路由中枢与三大缓存）、
> [ADR-018](../adr/ADR-018-通道唯一化与单例双缓存.md)（通道唯一化+单例双缓存零复制边界）。

---

## 1. 总览：两条工作流，汇入一条会话链

```
   生产工作流                探针/回归工作流
 PetService（桌宠）          PetLoop/DebugIntents（adb 轮）
 ─────────────             ─────────────────────
 点击浮窗（语音轮）          petloop --es q     文本轮（forcedQ 直注）
 聊天页打字发送（文本轮）     petloop --es wav   语音轮（旁挂 wav）
 convtest（真录音静音轮）    convinject/mic/src/bench 系列
        │                        │
        │  publish 请求事件（D-ROUTE-03 或后注记）  │（探针直调=Debug 豁免区）
        └────────────┬───────────┘
                     ▼
    ConversationEngine.runSessionLocked（sessionMutex 串行）
                     ▼
          三阶段：听 → 识别+判定 → 生成+朗读
```

**D-ROUTE-03 通道唯一化**：生产对话执行链只经**路由控制平面**（路由控制平面）——
UI/桌宠将请求发布到控制平面请求事件 (`RequestSessionStart` / `RequestTextSession(text)` /
`RequestAbort`)，`ConversationEngine.subscribeRouter` 独占订阅处理 (`handleRouterEvent`)
——生产面**没有任何地方直接调用**启动/打断/注入方法；Debug 探针直接调用保留（引擎调试
豁免区）；`replayChatAudio`/`chatSnapshot`=读面/回放面（非对话执行链）。控制平面上的
busy 预检（`isBusy()` 读面）保留了「受理失败可重试」的 UI 语义。详情见 [ADR-018]。

---

## 2. 启动时序（进程 → 路由中枢接线 → 待机）

```
MainActivity.onCreate
  ├─ 权限门：SYSTEM_ALERT_WINDOW + RECORD_AUDIO（pm clear 两路补启动照应）
  └─ autoStartPet
      └─ ▶ PetService（LifecycleService 前台）
          ├─ AppEngines.startPreload                【宿主装配点】
          │   ├─ AppRouteRegistry.installLogSink    【路由中枢接线：core LogSink 布 AppLog】
          │   ├─ ModelInstaller.installIfNeeded     【资产面：REQUIRED/OPTIONAL/DIRS 递归解压】
          │   └─ ConversationEngine.init()          【会话主控装配】
          │       ├─ AppRouteRegistry.selectAsr     【路由 ①：ASR 择优】
          │       ├─ SpeechRouter.selectTts([zh,en])【路由 ②：TTS 三级择档】
          │       ├─ LlamaLlmPort(…).ensureLoaded   【LLM 装配（Prefs/SAF 现场保留）】
          │       ├─ AppRouter.publish(TtsEngineSelected)【路由事件广播】
          │       └─ refreshPrompt / （调用方串行 warmUp）
          └─ PetRender 悬浮窗（PetState 驱动 bubble）
```

**可判读行（启动面，真实样本）**：

| 位置 | 现役判读行 |
|---|---|
| 装机/自愈 | `[ModelInstaller] 已递归解压 tts/kokoro-multi-lang-v1_1/espeak-ng-data：新写 355 件` |
| 自愈幂等 | `[ModelInstaller] 模型安装完成：新增 1，目录资产新增 0，跳过 18，缺失 0` |
| ASR 路由 | `[AppRouteRegistry] ── 通道=asr 择优 ──` / `#1 sherpa-zipformer-zh-en-trans 判据就绪 → 命中` |
| ASR 命中 | `[ConvEngine] ASR 档位: sherpa-zipformer-zh-en-trans` |
| TTS 路由 | `[SpeechRouter] ── TTS 路由需要 [zh, en] ──` / `#1 sherpa-kokoro-multilang-v1_1 判据就绪 + 语言全覆盖 → 命中` |
| TTS 命中 | `[ConvEngine] TTS 档位: sherpa-kokoro-multilang-v1_1（路由链 1 步，逐条见 SpeechRouter）` |
| 就绪 | `[ConvEngine] 全部引擎就绪` |
| VAD 路由（首录音时） | `[AppRouteRegistry] ── 通道=vad 择优 ──` / `#1 silero-vad 判据就绪 → 命中` |

---

## 3. 会话三阶段（runSessionLocked）

### 阶段 1：听（录音）

| 步 | 模块 | 语义 |
|---|---|---|
| 1 | `MicCapture.start`（app/audio/AudioIO） | AudioRecord 16k 帧输出（frameSize=320） |
| 2 | `ConversationEngine.vad`（lazy→Registry） | Silero 主档（判据：assets/silero_vad.onnx）→判据失格退化 `EnergyVad`（R-16 保底结构保持） |
| 3 | **语音缓存** `AudioRingBuffer.push` | 采集线程无条件 push（含静音；定长 4096 帧覆写 旧）；监视协程统计语音帧 |
| 4 | 静音 hold 收口 | `silenceHoldMs`（VAD 自适应面） |

**语音轮触发环（VAD→检测语音→IME）完整点**：探针 q 直注轮 bypass ASR（`turnLang` 局部推导）——纯语音面见 convtest/PetLoop wav 通道。

### 阶段 2：识别+判定

| 步 | 模块 | 语义 |
|---|---|---|
| 1 | `SherpaAsrEngine.accept/finish` | PCM 全量帧 → 转写文本 |
| 2 | `detectInputLanguage`（core/pipeline） | **turnLang** 判定（首 10cp：en 首拉丁 / zh 首码 CJK / 数字符号 10cp 不判定 → 回退 lastDialog） |
| 3 | `ttsEntry.sidFor[turnLang]` | **轮期路由查表（O(1)）**：引擎未声明该语种 → sid=null → 引擎内建 resolveSid/default 兜底；硅铁金铁线：Kokoro zh=47 / en=0 |
| 4 | 状态迁移 | `LISTENING → THINKING` |

### 阶段 3：生成+朗读

| 步 | 模块 | 语义 |
|---|---|---|
| 1 | `PetPromptBuilder.build`（persona/风格/lastDialog） | prompt 构造（noThink qwen 风格剥离思考块） |
| 2 | `LlamaLlmPort.chat` | llama.cpp JNI 流式 token（llamacpp 单 context 守卫=会话串行） |
| 3 | `SentenceSplitter.push` | token 流 → 句级切分 → `sentences` Channel |
| 4 | `synthesizeAndPlay`（synthJob 消费） | **播放面分流**：`engine as? StreamingCapableTts`（raw!=null → StreamingSynthesizer 句内流式，现役=VITS）；null → 整句合成（sidHint 由 turnSid 承接——Kokoro/Supertonic 面） |
| 5 | `VoicePlayer.play/playStreaming` | AudioTrack 按 `engine.nativeSampleRate` 构造（非引擎特判——D-ROUTE-01 能力面查询） |
| 6 | 收尾 | chatLog 入 bubble（user/assistant 对+PCM）→history 入 LLM 上下文（BoundedHistory 8 上限）→`AppRouter.publish(SessionDone)`→`sink.onDone(true)` |

**语音轮全判读行（真实样本——en 轮）**：

```
[ConvEngine] turnLang=en (lastDialog=en)
[SherpaTts] 合成 22 字 → 35818 采样 @24000Hz sid=0     ← EN 有声线（af_maple）
[SherpaTts] 合成 28 字 → 28612 采样 @24000Hz sid=0     ← 句切分流式（双句流）
```

**录制面判读行（convtest 真采样——静音轮）**：

```
[ConvEngine] 录音诊断: 时长=7.88s 首音延迟=-1ms 语音帧=0/总帧=394
[ConvEngine] 未采集到有效语音（sawSpeech=false 语音帧=0 总帧=394）
```

---

## 4. 路由决策点全列（图「路由」中心的边）

| # | 决策点 | 执行频率 | 载体 | 失败口径 |
|---|---|---|---|---|
| 1 | TTS 择档 | 装配期 1 次/进程 | `SpeechRouter.selectTts(root,[zh,en])`（D-ROUTE-01） | 部分覆盖降拣+无声警示；全 fail→`ModelMissingException` |
| 2 | ASR 择优 | 装配期 1 次 | `AppRouteRegistry.selectAsr(root)`（判据=asr/multi 4 件） | 全 fail→显式失败 |
| 3 | VAD 择优 | 首录音 lazy | `selectVad(assets)`（判据=silero_vad.onnx） | 失格→退化 EnergyVad（R-16 保底） |
| 4 | LLM 判据 | 装配期 | `llmMissing(root)`（工厂=Prefs/SAF 现场保留） | 缺件=装配试错→ERROR |
| 5 | 轮期音色 | 每轮 O(1) | `ttsEntry.sidFor[turnLang]` | 未声明语种→引擎内建 resolveSid 兜底 |
| 6 | 播放流式 | 每句 | `engine as? StreamingCapableTts` | —（能力面分流） |
| 7 | 打断 | 用户 | `conversation.abort()`（barge-in：`player.stop`+`mic.stop`+job cancel→IDLE） | — |

**路由中枢事件（AppRouter.publish 面）**：**观测面**（D-ROUTE-02）+
**控制面请求**（D-ROUTE-03）两类事件的封闭集：

| 类 | 事件 | 语义 |
|---|---|---|
| 观测面 | `TtsEngineSelected` / `SessionDone` / `ModelStatus` / `PetStateChanged` | 关键决策点广播——消费方自由订阅（发布就绪不强制消费） |
| 控制面请求 | `RequestSessionStart` / `RequestTextSession(text)` / `RequestAbort` | **生产唯一通道**指令——UI/桌宠 publish、`ConversationEngine.subscribeRouter` 独占处理 |

观测面事件不承载业务数据（DROP_OLDEST 不丢正确性）；控制面请求为指令面
（发布即期望执行——`handleRouterEvent` 与原方法同参直发，语义零变化）。

---

## 5. 三大缓存在流程中的位置（图「高性能」附属路件）

| 缓存 | 落地面 | 流程位置 | 高性能语义 |
|---|---|---|---|
| **语音缓存（单例）** | `VoiceCache`（D-ROUTE-03——input/output 双子区） | input=阶段 1 采集面（push→drain→ASR）；output=TTS 输出（接续面就绪） | 定长 4096 帧覆写；O(1) 统计；线程安全；帧引用共享 |
| **文本缓存（单例）** | `TextCache`（D-ROUTE-03）——history/chatLog/token 三视图 | history=LLM 上下文轮（8）；chatLog=bubble 面（50）；token=流式缓冲（接续面） | 上限淘汰；引用共享（2 分立实例合流单例） |
| 路由表 | `RouteTable`+Registry | 装配期判据面 | 缺失清单判据杜绝静默 |

**零复制契约（ADR-018 冻结条款）**：帧对象跨阶段**引用共享**——业务流程面零复制；
唯一允许的拼接=三边界例外（① ASR 引擎连续数组单次 join ② AudioTrack STATIC
先写满再播=真机 AudioFlinger STREAM 停滞约束——可靠性优先 ③ 重采样新数组）。
「播放最快」=播放为流水线第一出分支（句级流水 synthJob 不等 LLM 收尾）+
门禁 firstAudio 捕获先于 UI；STREAM 首 chunk 即播被边界②禁止（改=整句无声）。

---

## 6. 状态机（PetState——与 03-speech-pipeline §1 同一契约）

`IDLE`(待机) ⇄ LISTENING(录音) → THINKING(推理) → SPEAKING(朗读) → IDLE；
ERROR(任何阶段失败)；LOADING(进程启动解压+装配)。状态唯一出口=
`AppEngines.pipeline: StateFlow<PetState>`（桌宠/聊天页名分订阅面——
PetService `stateLabel` 面/`PetStateChanged` 事件并行就绪）。

---

## 7. 失败处理与显式失败口径（F-02 强化面）

| 面 | 语义 |
|---|---|
| TTS 全候选判据失格 | `selectTts` 返回 null → init 抛 `ModelMissingException`（杜绝静默回落系统引擎） |
| 部分覆盖降拣 | 命中 zh-only 引擎时 log 「缺语输出将无声」行（可解释警示——不再是黑盒无声） |
| ASR 判据缺失 | Registry null → 显式异常（D-ASR-01 语义保持） |
| VAD 判据失格 | Silero→EnergyVad 保底（唯一允许的引擎级回落——R-16 面约定） |
| 录音空采集 | 「未采集到有效语音」warn → 回 IDLE（不误报错误） |
| LLM 空回答 | FALLBACK_ANSWER 朗读（兜底面：03-speech-pipeline §6） |

D-ROUTE-01 缺陷根因三层（判据缺失→静默回落→无能力声明）已被本流程的
「判据=文件清单×能力=如实声明×每步 log」三防线收口——en 轮判读点见 §3 现场样本。

---

## 8. 与目标架构图对照（节点映射与遗留）

| 图中模块 | 落地面 | 备注 |
|---|---|---|
| 路由（中心） | `AppRouter` + 判据注册面（#1-#7 决策点） | 星型拓扑已落；消费端渐进 |
| 录音 | MicCapture（判据=权限）+ AudioRingBuffer | |
| 文本输入 | 文本轮通道（聊天页/PetService.startWithText/探针 q） | |
| 多语言语音播放 | TTS 三引擎（SpeechRouter 表）+ VoicePlayer（能力面 sr） | EN 收口实线 |
| 多语言语音识别 | SherpaAsrEngine 过 Registry | D-ASR-01 唯一双语档 |
| LLM | LlamaLlmPort（判据入表、工厂现场保留） | 后续卡可入表 |
| VAD | SileroVad 过 Registry | EnergyVad 保底 |
| 主界面/设置页/对话页 | AppEngines.pipeline StateFlow | ChatPage 1s 轮询保留（订阅面就绪后渐进接入） |
| 桌宠 | PetService+PetRender（状态驱动） | |
| 文件储存 | ChatArchive/ModelPaths | |
| 设置 | Prefs | |

---

## 9. 关联

- [03-speech-pipeline.md](03-speech-pipeline.md)（句级流水/barge-in/音频格式契约）
- [ADR-016](../adr/ADR-016-语音引擎可解释路由表.md) / [ADR-017](../adr/ADR-017-路由中枢与三大高性能缓存.md)
- `AGENT DOC`：[06-repo-layout.md](06-repo-layout.md)（模块地图）、VOICE.md（引擎档表）
- 任务卡：D-ROUTE-01（TTS 路由表+EN 有声）、D-ROUTE-02（路由中枢+三缓存）
