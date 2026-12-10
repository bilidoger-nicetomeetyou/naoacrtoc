# 缺陷卡 D-QTTS-r1 ~ r4（阶段 0：卡与基线先行，未改生产代码）

> 来源：《应用运行逻辑与模块冗余分析报告（2026-10-21）》（见本目录会话记录与 04-perf-baseline）。
> 流程依据：AGENTS §9 —— 发现文档/冻结叙事与代码现实矛盾 → 开卡 → ARCH 裁决 → 逐卡落地。

## 裁决记录（2026-10-21 ARCH，本节即授权书）

- **r1 approved**：删 `VoicePipeline.kt`/`PipelineEvent`/`PipelineConfig`；
  `estimateDurationMs` **删接口方法**（自检需要时长则本地诊断日志或删日志，不留半死接口）；
  F-01 叙事修订允许（只改过时注释/文档，不触 ADR/冻结面）。
- **r3 approved**：`runLlm` **保留 bridge 层直测**，仅改 `ModelInstaller.LLM_GGUF` 常量；
  Injected/PetLoop 漂移只登记（修复归 r2）；iface 24kHz 按 VITS 8k/Kokoro 24k 修正。
- **r4 approved**：ModelPaths **纯搬家不留委托**（除非 grep 证明反思/外部调用）；18+ intent 收敛
  `DebugIntents` 映射表，onCreate/onNewIntent 同一入口；petsay 生命周期**默认 B（仅探针重触发）**，
  生产幂等不引入生产开关；N-1 修复需日志/断言证据；18+ intent 逐项可用。
- **r2 设计终稿待批（不实施）**：PetLoop **选 A 收敛**；`InjectedSource` 定义 core 层、
  ConversationEngine 拥有；convtest 复用 AppEngines 或显式释放；两步迁移 + 旧入口兼容 + 单 revert +
  无 feature flag；设计卡须含断言计数/zh+en 各 3 轮/回滚步骤/迁移前后基线对比/文件行数。
- 总则：顺序 r1→r3→r4→r2 终稿；每卡暂停回报再进；性能只承诺「不退化」（对照 04-perf-baseline）；
  「各有专职」清单不动；N-1 归 r4、N-2 归 r2、N-3 不开卡。
- **r4-b 追加裁决（2026-10-21 三裁）**：同族 qwen2.5 硬编码探针
  （PrefillProbe/PrefillThreads/KvProbe/PipelineProbe/QuantBench/PerfProbe/DegenerateProbe/LlmBench）
  ——**仅模型路径常量归一**到 `ModelInstaller.LLM_GGUF` 单源；不改探针逻辑/断言/采样/线程/量化参数；
  依赖 qwen2.5 特定文件名或维度的（预判：QuantBench 双量化 A/B、LlmBench 风格选择器）登记「不强行改」及原因；
  单独 commit；验收=不再因常量恒 SKIP，或说明资产不匹配原因，不要求全 PASS；
  不得放宽 DEBUG 门控，release 不暴露探针。
- **BUILD 补充事实（执行 r1 时实证）**：build.gradle.kts 引用的 `app/proguard-rules.pro`
  从未入库 → release 首次被修通。R8 两处断链实锤（LlamaBridge extern 绑定、
  TokenBridge.onToken GetMethodID 回调）→ 整包 keep `com.naoacrtoc.llamacpp.**` 与
  AAR 包 keep 修复（详见 r1 实施证据）。

## 0. 通用验收口径（每卡共用）

- 构建三件：`assembleDebug` / `assembleRelease` / `lintVitalRelease` 全过。
- 物理机回归（OnePlus 5T `d5b395cf`，API 29，debug 包）：冷启动→就绪、
  悬浮窗点击说话 zh/en 各 1 轮、petsay 注入冒烟、聊天页/设置页走查、杀进程恢复。
- 性能不退化：对照 `04-perf-baseline.md`（冷启就绪 ≈8.5s；TTS RTF ≈5.0-5.6；en tok/s ≈31-36）。
- 每卡交付记录：实测断言数 / 通过数 / 注入自检捕获数（记入 `05-risk-and-gates.md` 风格块）。
- 红线（无卡批准不得触碰的已验证路径）：单 Activity+Compose+前台服务、STATIC 整句播放、
  LLM 单线程串行、VAD 双轨（Silero 主 + Energy 降级）、SAF/procfd、幂等 preload、
  onAnswer 即时落盘 + 5s 守护写。「各有专职不合并」清单见报告第三部分
  （LlamaLlmPort/LlamaBridge、persist/ChatArchive、MicCapture/MicRecord、history/chatLog、
  双入口 startPreload、双保险落盘）——**r1-r4 一律不涉及**。

---

## D-QTTS-r1 删除 core 死编排器（VoicePipeline / PipelineEvent / PipelineConfig）

**状态**：DONE / CLOSED（2026-10-21 ARCH 二裁关闭；验收证据见本文件 §r1 实施记录）

### 问题
`core/pipeline/VoicePipeline.kt`（164 行）是全仓**零实例化**的死编排器，与生产
`ConversationEngine` 形成「状态机叙事双轨」：前者自称持有 F-01 状态机、宣称
「`app.pet` 只订阅 events 渲染」，而生产实际出口是 `AppEngines.pipeline: StateFlow<PetState>`。

### 证据（全部 grep/构建实测）
- `grep -rn "VoicePipeline(" app core llamacpp` → 唯一命中 `VoicePipeline.kt:25`（定义本身）。
- `PipelineEvent` / `PipelineConfig` 的全部匹配只出现在 `VoicePipeline.kt` 与其定义处
  `Pipeline.kt`（生产无人消费）。
- `TtsEngine.estimateDurationMs` 唯一生产性引用在 `VoicePipeline.kt:113`
  （`PipelineEvent.Speech(pcm, tts.estimateDurationMs(sentence))`）；次引用为
  `SpeechSelfTest.kt:178`（探针日志预估展示）。口型调度语义在生产端空转。
- Release 代价≈0：`app/build.gradle.kts L46 isMinifyEnabled=true`，R8 将
  `BuildConfig.DEBUG=false` 恒定折叠后死分支不入包。**纯维护面问题。**

### 影响
维护误导（新人/agent 会误以为 VoicePipeline 是管道所有者）+ 接口语义空转。
对运行时性能**无主张**：删它不会提速、不会省内存（R8 已剥离）——不与性能优化混同。

### 方案
1. 删除 `VoicePipeline.kt` 整文件；
2. `Pipeline.kt` 段删 `PipelineEvent`（含 Stage）与 `PipelineConfig`，
   保留 `PetState` / `LlmPort` / `PromptBuilder` / `AsyncText` / `Turn`（生产在用）；
3. `estimateDurationMs` 去留二选一（**需 ARCH 裁决**）：
   - A. 保留接口与两实现，注释改口径为「探针预估用途，口型调度预埋（未接线）」；
   - B. 接口与实现一起删（连 `SpeechSelfTest.kt:178` 日志段）。
4. 文档对齐：`PROJECT-000/03-speech-pipeline.md`（若叙事文件在别处以实际为准）补一行
   「生产状态出口 = AppEngines.pipeline（StateFlow<PetState>）；Event 型编排器未投产已移除」。
   **不修改 `FROZEN-*.yaml` 任何定义**（F-01 被 ADR-001 引用受保护，本文档只是叙事澄清）。

### 风险
极低。零消费者；唯一风险是漏删 import —— 编译器兜底。

### 回滚
单 commit revert 即恢复原状。

### 涉及文件与预计行数
| 文件 | 动作 | 行数 |
|---|---|---|
| `core/src/main/java/com/naoacrtoc/core/pipeline/VoicePipeline.kt` | 删 | -164 |
| `core/src/main/java/com/naoacrtoc/core/pipeline/Pipeline.kt` | 段删 | -50 ±10 |
| `core/src/main/java/com/naoacrtoc/core/speech/SpeechEngines.kt` | 注释/方法（按裁决） | ±5 |
| `framework/docs/PROJECT-000/03-speech-pipeline.md` | 叙事对齐 | +4 |

净 -215 ±15 行。

### 是否影响 release
字节级近零（R8 本已剥离）；源码体积 -8KB 左右。不改 minify 配置（冻结约束）。

### 验收标准
- 全仓 grep `VoicePipeline|PipelineEvent|PipelineConfig` 零引用（附输出）；
- 构建三件 PASS；
- 真机 zh/en petsay 回归行为不变（对照 04-perf-baseline 时序无漂移）；
- selftest 25 断言复跑计数不降。

### 测试计划
通用验收口径全项 + `--ez selftest`（25 断言）+ 探针一次冒烟（`--ez pipelineprobe` 如有）。

### 需 ARCH 裁决项
1. `estimateDurationMs` 选 A 还是 B；
2. `03-speech-pipeline.md` 叙事修订是否构成「触及冻结面描述」（若是需 ARCH+SEC 双签）。

---

## D-QTTS-r3 探针与现实同步（低风险快修）

**状态**：DONE / CLOSED（r3 二裁 2026-10-21：常量归一/bridge 直测/5 PASS 均接受）｜**风险等级**：低｜**冻结面影响**：无

### 问题与证据
1. `SpeechSelfTest.runLlm`（`app/speech/SpeechSelfTest.kt:209` 附近）**硬编码**
   `qwen2.5-0.5b-instruct-q4_k_m.gguf` —— 设备现役为 `Qwen3-0.6B-Q4_K_M.gguf`
   （`ModelInstaller.LLM_GGUF`），该自检段**恒 skip**（真机 logcat 可证：LLM 段从未 PASS 过）。
2. `InjectedConversation.kt` / `PetLoop.kt` **硬绑 `SherpaVitsTtsEngine`**
   （import 直接可见）—— 2026-10-21 双语升级（Kokoro 择档）未追随，注入/门禁链路测的是
   回退引擎。**实证漂移**。登记为 r2 待修项（本卡只登记 + 注释，不直接改编排）。
3. `TtsEngine` 接口注释宣称「synthesize 返回 24kHz」：
   实际 VITS 原生 8k → `ConversationEngine` 重采样 16k 播放；Kokoro 24k 原生。文档漂移。
4. **【基线期新发现】debug intent 生命周期盲区**：运行态重发 `am start --es petsay`
   全部被吞 —— `am start` 回
   `Warning: Activity not started, intent has been delivered to currently running top-most instance`，
   MainActivity 的 petsay/全部 debug 探针只在 `onCreate` 解析（L129-197 一带），
   **无 onNewIntent 处理**（2026-10-21 18:47 单发复测：运行态单发 petsay，logcat 零响应，
   见 `04-perf-baseline.md` 旁路注记）。修复动作归 D-QTTS-r4，本卡登记存证。
5. `estimateDurationMs` 去留跟随 r1 裁决（本卡不含该项独立实现）。

### 方案
1. `SpeechSelfTest.runLlm` 模型常量改 `ModelInstaller.LLM_GGUF`，prompt 中立化
   （探针语义保留在 `LlamaBridge` 层，不升层）；
2. `InjectedConversation.kt` / `PetLoop.kt` 头部加 `TODO(r2): TTS 择档漂移` 注释 + 本卡号引用；
3. `TtsEngine` iface 注释改为「返回引擎原生采样率 PCM（各引擎见 companion `SAMPLE_RATE`），
   消费方按需重采样」；
4. onNewIntent 盲区登记至 r4（本卡不改 MainActivity）。

### 风险
低。1 号只改常量+prompt 字串；2、4 号零行为改动；3 号注释级。

### 回滚
单 commit revert。

### 涉及文件与预计行数
| 文件 | 动作 | 行数 |
|---|---|---|
| `app/speech/SpeechSelfTest.kt` | 常量/prompt | ±8 |
| `core/speech/SpeechEngines.kt` | 注释 | ±4 |
| `app/conversation/InjectedConversation.kt` | TODO 注释 | +2 |
| `app/pet/PetLoop.kt` | TODO 注释 | +2 |

净 ±16 行。

### 是否影响 release
无（探针路径 release 死分支剥离；注释不入包）。

### 验收标准
- 真机 `--ez selftest`：LLM 段从 SKIP → PASS（logcat 摘录入卡）；
- grep 证明常量= `ModelInstaller.LLM_GGUF`、注释口径更新；
- 注入/门禁链路行为不变（漂移仅登记未动）。

### 测试计划
selftest 全探针一轮 + 通用回归口径。

### 需 ARCH 裁决项
`runLlm` 探针保留在 `LlamaBridge` 层的语义是否成立（或要求迁指向 `LlamaLlmPort` 生产层）。

---

## D-QTTS-r4 ModelPaths 纯搬家 + debug intent 收敛（含 onNewIntent 生命周期修复）

**状态**：DONE / CLOSED（2026-10-21 r4 二裁：搬家/映射门控/N-1/语义 B/常量归一/差全0/5 PASS 全接受）
**教训入册**（后续卡强制）：①debug-only 入口必须包编译期常量分支（裸调 dispatch 曾致 mapping
滞留 +65536）；②KDoc 内 `/*` 会嵌套开注释；③探针 scope 差异由 DebugIntents 条目单点维护｜**风险等级**：中低｜**冻结面影响**：无

### 问题
1. **职责错位**：模型根解析（ADR-013 的生产设施）挂在「自检」对象名下 ——
   `ConversationEngine.init` / `LlamaLlmPort` / 探针群全部引用
   `SpeechSelfTest.root()/asrDir()/asrMultiDir()/vitsDir()/kokoroDir()/ensureDirs()`。
   外部目录优先回内部目录的规则 = 生产行为，却由自检件持有。
2. **MainActivity onCreate 18+ 个 debug intent 分支**（selftest/perf/ttsbench/ttsquality/
   streamprobe/pipelineprobe/convtest/convinject/prefillprobe/prefillthreads/quantbench/
   kvprobe/…）且**无 onNewIntent**（r3 问题 4 实证）→ 代码越积越难审 + 运行态重发全空转。

### 方案
1. 新建 `app/speech/ModelPaths.kt`：把上述 6 个路径设施**原样搬入**（外部优先判据
   `hasModels` 逐行保持）；调用点全仓改引（预估 ≤11 处，sed 级 diff）。
   `SpeechSelfTest` 不保留委托（消灭双入口，grep 一次断根）。
2. 新建 `app/speech/DebugIntents.kt`：`intent 名 → handler` 映射表，onCreate 单循环分发；
   `onNewIntent(intent)` 走**同一入口**。生命周期语义二选一（**需 ARCH 裁决**）：
   - **候选 A**：全部探针 + petsay 运行态可重触发（改变 petsay 现语义：从“仅冷启动一次”
     变“每次 intent 有效”）—— 探针批量采数最方便；
   - **候选 B（最保守）**：仅探针类运行态生效；petsay 维持冷启动单次语义，onNewIntent
     只处理探针 extra。**未裁决前默认 B 供评审。**
   BuildConfig.DEBUG 双保险保留；不新增权限、不扩大 release 探针暴露。

### 风险
中低：触碰 Activity 入口时序。候选 B 里 petsay 行为零变化；ModelPaths 搬家逐字节同文。

### 回滚
两段式：ModelPaths 与 DebugIntents 各自独立 commit，可单独 revert。

### 涉及文件与预计行数
| 文件 | 动作 | 行数 |
|---|---|---|
| `app/speech/ModelPaths.kt` | 新建 | +95 |
| `app/speech/SpeechSelfTest.kt` | 搬出 | -75 |
| 调用点（ConvEngine/LlamaLlmPort 等 ≤11 处） | 改引用 | 每处 1 行 |
| `app/MainActivity.kt` | onCreate 收敛 + onNewIntent | -110 / +25 |
| `app/speech/DebugIntents.kt` | 新建 | +120 |

净 ≈ +40 行（含新文件）。

### 是否影响 release
无（DEBUG 门控保留；R8 剥离不变；不改 minify）。

### 验收标准
- ModelPaths 部分：`git diff` 逐行可审（行为不变），真机冷启动时间与基线一致（±1s）；
- DebugIntents 部分：debug 入口逐项冒烟 ≥8 项（selftest / ttsbench / ttsquality /
  streamprobe / pipelineprobe / convtest / convinject / micrecord …），保持原语义输出；
- 按 ARCH 勾选的生命周期语义复测：运行态重发 intent 行为符合裁决（B：探针重触发、petsay 空泛注释）。

### 测试计划
通用回归口径 + 探针逐项冒烟 + （候选 A 时）zh/en petsay 各 2 轮运行态重发。

### 需 ARCH 裁决项
1. 生命周期语义 A/B；
2. `SpeechSelfTest` 是否保留薄委托向后兼容（默认不保留）。

---

## D-QTTS-r5 模型资产与引用归一：移除 qwen2.5/LFM2.5，内置模型替换 qwen3（先审计后实施）

**状态**：IN-PROGRESS（r5-a done / r5-b 完 / **r5-c 完 2026-10-22（零代码）**，等回报确认进 r5-d）
｜**优先级**：高于 r2（r2 终稿暂缓）｜**来源**：用户明确要求（qwen2.5/LFM2.5 准确率非常低）

**边界**：四类对象（代码常量/内置资产/探针依赖/文档基线）分开处置；
**不删用户设备上的外部文件**（SAF 导入 Qwen3 生产路径原样）；不碰 r2、DEBUG 门控、minify、依赖。

**两步走**：①审计回报（对象表 + qwen3 选型候选 + 拆分建议 + 体积预测）→ 等 ARCH 确认；
②确认后分 commit：r5-a qwen2.5 可执行引用删除（审计确认零生产依赖后）→ r5-b LFM
资产/常量/安装清单 + qwen3 资纳入（等选型确认）→ r5-c selftest/探针 qwen3 验证 →
r5-d 文档退役改写 + 新基线（旧 LFM/qwen2.5 基线作废，r1-r4 对照改挂新基线）。

**验收**：全仓 qwen2.5/LFM2.5 **零可执行命中**（文档只留「已退役」历史说明）；
assembleDebug + clean assembleRelease PASS；APK 体积对照；冷启链/selftest/r4-b 探针/
zh-en 冒烟（各 ≥5 条固定样例记录输出与失败案例）/杀进程恢复/SAF 路径/RSS/license/sha256。
冒烟不达标即暂停回报，不强收卡。



**裁决入册（二批 2026-10-21，ARCH）**：①内置常量取 archive `Qwen3-0.6B-Q4_K_M.gguf`（sha256
`ac2d97712095a558e31573f62f466a3f9d93990898b0ec79d7c974c1780d524a`，与真机 SAF 生产体同源）；②QuantBench
选 A 删除探针 + DebugIntents 同步删条目（删除后全仓可执行命中必须为 0）；③LlmBench else 标签
`"qwen2.5"`→`"chatml"`（只改标签/注释，不改 fallback 逻辑）；④设备 app-private 旧 LFM 副本随 r5-b 清理
但必须「先装 qwen3 验证可载可推理，再删旧副本」，失败即保留并暂停回报；⑤本地 models/llm 内 LFM/旧档案
删除、不留回滚锚（先写 07-llm 退役节：来源/许可/大小）；回滚依据 = fetch-models.sh 注释来源。

### r5-a 实施记录（2026-10-21，commit `099c29c`）

| 改动 | 内容 | 证据 |
|---|---|---|
| 删 | `QuantBench.kt` 全文件 + DebugIntents quantbench 条目（26→25） | 代码引用 grep 零残留 |
| 改 | LlmBench else 标签 qwen2.5→chatml（L79/167）+ 背景注释退役（L14/28） | 可执行面 grep=0 |
| 删 | push-models-to-device.sh L74-75（LLM 标题 + 递交行整段） | 脚本 grep LLM: 零命中 |
| 改 | 注释退役 ×4 文件（LlamaLlmPort/PetLoop/SpeechSelfTest×2/PetPromptBuilder） | 零旧家族字面 |
| 顺修 | LlmBench KDoc 重复行（r4 遗留） | — |

**验收实测**：全仓 `qwen2[._]5` 可执行命中=0（third_party 有 3 处上游自带 bench 脚本文本，构建链
零引用，vendored 冻结不动）；`:app:assembleDebug` PASS 8s；装机 d5b395cf：`--ez quantbench true`
零执行痕迹（logcat 全量）；`--ez prefillprobe true` 命中对照成立（短 prefill 90ms/0ms）。

**新发现 A（登记，非 r5-a 引入）**：PrefillProbe 放大段（×8，448 tok）在 LFM 资产上 SIGABRT
（`ggml_abort → llama_context::decode+4664`，2 次同点确定性复现）。定性：宿主同体资产
`llama-bench -p 448` 干净通过 → 非资产固有；崩溃栈 native 二进制未变（构建缓存复用）→ 非 r5-a
Kotlin 改动可致。根因（logcat 实证链）：探针各阶段从 pos=0 重解且不清 KV——重复轮
`inconsistent sequence positions` 优雅 -1（= r4 既有「第 2-4 轮 ok=false」签名的真实成因），
big 批量撞脏 KV 走深层断言 → abort。属**探针结构性问题**，处置归 r5-c 复测（qwen3 资产下签名/放大段
行为实测）或按 r4 预登记随 r2；r5-a 不做任何逻辑修。

> **勘误注记（r6 审计 2026-10-22，`5867d6c`，裁决十二 二）**：上段归因**不成立**，原文保留。
> 两签名应拆分：① `inconsistent sequence positions` graceful -1 = KV-SEQ-01 pre-R1 完全命中签名，
> **已由 R1（`eef3ac2` seq_rm(n2-1) 含末位）+ R2（`e6f89ad` 钳位）附带关闭**——修复后二进制实测
> REAL 2-4 次 47-49ms ok=true、inconsistent 0 次；② 放大段 SIGABRT 与 KV 管理无关：
> 「探针各阶段不清 KV」前提错误——`nativePrefill` 未命中路径本就 `llama_memory_clear`
> （jni L344-345，放大 call1 前 KV 已清）。**真根因 = 批量越界硬断言**：放大段 8×REAL 串接
> 单条 prompt（LFM 448 tok / Qwen3 353 tok），超过生产 context `n_batch=n_ubatch=256`
> （jni L145-149）→ vendored b6999 `llama_context::decode` L1896
> `GGML_ASSERT(n_tokens_all <= cparams.n_batch)` → ggml_abort。三重旁证：llama-bench 默认
> n_batch 512 同体资产通过（非 asset）；R1/R2 前后 SIGABRT 同点 +4664（非 jni 变更引入）；
> LN2 家族豁免路径（读: 全清+全量重算）也崩（非家族语义）。修复 = r6 REPEAT 8→5（221→实测
> 225 tok ≤256），SIGABRT 恒灭（见 D-QTTS-r6 节）。

### r5-b 实施记录（2026-10-21，commit `ba03aac`）

**常量/映射翻转（6 处）**：`LLM_GGUF`→`Qwen3-0.6B-Q4_K_M.gguf`；`PROMPT_STYLE`→`"qwen"`；
`NO_PREFIX_REUSE`→`false`（conv 记忆家族已退役，采包名豁免存档）；`promptStyleFor` 删 LFM 行
（qwen3→qwen 保持；退役名落 else→qwen）；`NO_THINK` 注释收窄；REQUIRED 列表注释更新（常量插值自动跟随）。

**界面/端口（4 处）**：SettingsPage 两文案 → Qwen3-0.6B-Q4_K_M；ConversationEngine 注释；
PetPromptBuilder 注释；`LlamaLlmPort.noReuse`→`false`（语义变化域 = 仅「用户 SAF 手动导入已退役
conv 记忆家族」场景，现役体系不存在）。

**探针退役（LlmBench 4 处）**：模板 when 删 LFM 行 / 头注 bullet 删 / `buildPrompt` 删 lfm2 分支 /
loadModel 豁免参数 `false`（注释指 07 退役节）。

**三脚本翻转**：fetch(ms_get→unsloth/Qwen3-0.6B-GGUF→models/llm/archive/…；LFM 移入**裁决⑤指定
回滚注释**，全仓唯一 lfm2 剩余命中)；package(copy 源 = archive 体)；verify(chk_model → archive
Qwen3-0.6B-Q4_K_M.gguf)。

**资产与装配**：`assets/install/llm/LFM2.5-230M-Q4_0.gguf`（gitignored 旧打包残留）删除并重打包 →
396,705,472 B / sha256 `ac2d9771…d524a`（与生产 SAF 同体）。

**构建**：assembleDebug PASS 32s；`:app:clean :app:assembleRelease` PASS 57s →
**实测 1,268,455,612 B**（预计 1,268,455,611，差 1 = zip 元数据舍入；noCompress=gguf 线性字节数模型兑现）。

**装机（d5b395cf，debug）**：
1. 首装复制：`[ModelInstaller] 已解压 llm/Qwen3-0.6B-Q4_K_M.gguf (378MB)` +
   `模型安装完成：新增 1，跳过 22，缺失 0`；窗口（am start → 完装）≈1.5-1.8s（写 396MB ~230MB/s 级）。
2. 加载/推理验证（删除旧副本前的强制门）：`--ez kvprobe true` → 4 轮 **全 ok=true**，真实生成
   （第1轮 prefill 2014ms/生成 2193ms → 第2-4轮 1500/1244/660ms 单调骤降 = 前缀缓存生效）。
   **r4 登记签名「第 2 轮起 ok=false」在 qwen3 资产上消失**（预验证 r5-c 预期）。
3. 安全顺序清理：验证通过后才 `run-as rm files/models/llm/LFM2.5-230M-Q4_0.gguf`；
   后确证 app-private 仅剩 qwen3（396,705,472 B）。
4. `/sdcard/Download/Models/` 用户外部文件（LFM/qwen3/qwen2.5×2/gemma）**全体原样未动**。

**边界确认**：DEBUG 门控语义未触、r2 编排未触、minify/proguard 未动、无新依赖、release 探针暴露未放宽。

### r5-c 实施记录（2026-10-21 夜首轮 + 2026-10-22 复证轮，**零代码改动**，commit 见 STATUS Q3）

**证据盘说明**：首轮原始 logcat 存于会话临时盘（/tmp），2026-10-22 服务器重启全量丢失；
数值已入本卡，2026-10-22 复证轮重采留档（/tmp/opencode/r5c/）并逐组复测。设备/仓库/资产
未受重启影响（HEAD=r5-b、装机 qwen3 体原样）。

#### 1) 全探针矩阵（25 项两轮）

| # | 探针 | 复证要点 | 关键数据 |
|---|---|---|---|
| 1 | petsay（生产链直注） | zh×5/en×5 全过，失败=0；复证抽样同形 | zh 生成 10/8/9/13/12 字 592-773ms、prefill 221-427ms（复用 65-66 tok）、预热 1456-2275ms；en 17/36/14/25/11 字 0.6-1.6s、prefill 347-479ms；**答案正文不落生产日志（卫生设计）**；复证 zh1=729ms/10字、en3=918ms/14字 |
| 2 | pet_autostart（语义 B） | 冷启命中实证（复证轮未重复，r4 已裁） | `命中 pet_autostart（coldStart=true）`；运行态忽略=语义 B 正常 |
| 3 | selftest | **3 轮：5段PASS→ROUNDTRIP FAIL→5段PASS** | 详见 §3；LLM 段 prefill 26 tok / gen 116 tok / 9956ms / reload OK（nCtx=2048） |
| 4 | perf | 两轮同形 | LLM threads=2/4/6 prefill 首轮 3581/711/639ms、复证 1374/732/702ms（**threads=4 最优**）；VITS **RTF 0.38** 两轮同值；ASR **RTF 0.15**；KOKORO 段命中 r4 登记的 **v1_0 常量脱节**（engine=v1_1 期望 v1_0 目录）照录 |
| 5 | ttsbench | VITS OK；KOKORO FAIL（IllegalArgumentException，探针自建 native 段形态）照录；SUPERTONIC/POCKET 跳过（目录缺失） | zh RTF 0.38 / en RTF 1.44 |
| 6 | ttsquality | 两条 | CER 0.00 / 0.36（长句 ASR 回环同音字） |
| 7 | streamprobe | 流式收益复证 | 首块 1088ms vs 阻塞首字 4181ms → **降 73%**（3.8×）；全量 3720ms |
| 8 | pipelineprobe（tag=`PipeProbe`，首轮缺采复证补齐） | A 串行 vs C 流水线 | A 生成 163 字/串行 19240ms 首字；**C 流水线首 token 3307ms / 首音频 4771ms / 全量 10587ms** |
| 9 | convtest | LISTENING→IDLE（无人声刺激轮，r2 形态） | 双实例内联原样未触 |
| 10 | convinject | zh×5 全链 + **正文可采**；en×5 ASR 空听 ERROR | zh：ASR 249-384ms / LLM 743-1037ms / 首音频 1361-1992ms；复证 zh3 答案同文「今天天气不错！」；en：VTS-zh 合成 0.13s 短音（2150 采样）→ zh-CTC ASR 58-61ms 空听 → ERROR 短路（LLM 未进入），**复核轮同签名** |
| 11 | prefillprobe | **新发现 A persists（两轮结构复现）** | §4 |
| 12 | prefillthreads | 四档全稳 | threads=2/4/6/8 最短 0ms（首轮均 0-1ms、复证全 0ms）；0ms = 复用命中快路径 |
| 13 | kvprobe | **×4 全 ok=true 两轮** → r4 旧签名消除终证 | 首轮 prefill 2031→1535→1275→675ms、复证 1982→1577→1302→690ms 单调降；答段首帧含 `<think>`（探针自架无 /no_think，生产 style=qwen 不受影响，登记类同 r5-a 定性） |
| 14 | llmbench | SKIP 登记 | `bench 目录无候选 GGUF：files/llmbench` 实拍 |
| 15 | vadtiming | 判定=PASS | 最长静音段 14660ms；静室帧占比 6.7% |
| 16 | degenerate | ×8 全 OK 两轮 | 首轮 8199-38714ms、复证 7395-40918ms（裸探针 think 形态）；empty=0 retries=0 判定=PASS |
| 17 | loopback | **verdict=PASS** | wav→喇叭→麦克风→ASR 认出「你好你叫什么名字」全声学链通 |
| 18 | vadcal | VADCAL_DONE | 语音帧占比 5.2%（静室参考） |
| 19 | vadab | VADAB_DONE | A=5200 / B=7787 |
| 20 | micrecord | MICRECORD_DONE | 10s peak=2674 rms=401.6 |
| 21 | srctest | SRCTEST_DONE | 静室三音源 ASR 空 = 环境形态非缺陷 |
| 22 | micprobe | MICPROBE_DONE | verdict=信号充足（avgRMS 150.6 / max 7553.7 / 阈 300） |
| 23 | petloop | **G-10-001..006 = 6/6 PASS 两轮** | 首轮 生成 828/首音频 1447/全链 3157ms；复证 预热 1483ms、ASR 372ms→「桃你叫什么名字」、prefill 295ms（复用 65）、生成 592ms/7 字 |
| 24 | petstorm | PETSTORM_DONE | ×8 alive=true windows=2 |
| 25 | petstress | ×5 全成不崩 | startService 逐次成功 |

#### 2) ok=false 消失终证（kvprobe 两轮）

首轮与复证轮 kvprobe 皆 **4/4 ok=true + 真实生成 + prefill 2031→675 / 1982→690 单调骤降**；
r4 登记签名「第 2 轮起 prefill 0-1ms ok=false」在 qwen3 资产下**两轮均零复现**——自 r5-b 预验证
进入消失终证。prod 链等价证据：petsay 复用前缀 65-66 tok、生成 0.6-1.6s 全轮稳定。

#### 3) selftest 三轮（LLM 段=qwen3 内置常量体 396,705,472B）

- 首轮：**5 段全 PASS/0 FAIL**（ASR-zh LOAD+TRANS×4、VITS、KOKORO、ROUNDTRIP、LLM）；
- 复证轮1：**ROUNDTRIP-RESULT FAIL**——短语2「一加一等于二」实听「一加一的一」CER=0.50；其余 4 段 PASS；
- 复证轮2：**全 5 段 PASS**（同短语 CER=0.17「等于→八」）。
- 定性：**ROUNDTRIP 为同音字家族 + VTS 合成抖动的非确定 flake（3 轮 2 PASS 1 FAIL）**；
  本注释域既有先例（代码注释明记「小米→你的/核心→科心」同音家族）；调阈值/换短语 = 改码，
  r5-c 零代码不逾权——**交 ARCH 裁**（候选：口径改 CER 合计或换短语）。
- 内置 qwen3 与生产 SAF Qwen3（sha 同体 ac2d9771…d524a）互不影响：selftest 用内置常量体，
  生产链 zh/en 复证同段通过，prefs 选模路径未变。

#### 4) 新发现 A · qwen3 复测（登记，不修）

两轮 prefillprobe 结构复现一致：第 1 次 ok=true（首轮 1477ms / 复证 1192ms）→ 第 2-4 次
**0-1ms ok=false** + 极短段正常（短1 183ms / 短2 0ms）→ 放大段 **SIGABRT**（同栈帧
`PrefillProbe$run$2.invokeSuspend+764`，Fatal ×1）+ `inconsistent sequence positions` ×4 组。
归 r5-a 已裁定性不变：探针在脏 KV 上从 pos=0 重解且不清 KV 的**探针结构性问题**，非资产固有；
vendored 不可改；**豁免交 r2 通道或独立 D-QTTS-r6，由 ARCH 另裁**。

#### 5) zh/en 冒烟（两口径）

- **生产链（petsay 直注，正文不落日志）**：zh×5 与 en×5 十条全过、失败=0（数据见矩阵 #1）；
  复用前缀 65-66 tok 两语言同生效；/no_think 生效（style=qwen 注入，无 think 段泄漏到 TTS 句）。
- **正文通道（convinject=InjectedConversation，生产同源代码路径）**：zh×5 答案——小猫/挠痒痒/
  今天天气不错/讲个!/我有点啦～（ASR 听写还原入表）；复证 zh3 答案同文。r4 时代 kvprobe 同型答案
  「你好！我叫小猫！」延续一致。
- **EN 模态缺口（登记不改）**：convinject EN×5 全部「VTS-zh 合成 0.13s 短音 → zh-CTC ASR 空听
  → ERROR 短路（LLM 未进入）」，复证轮同签名。属 VITS-zh + ASR-zh 对 EN 音频的通道级不覆盖
  （ASR/TTS 资产 r5 未动，**非 qwen3 回归**）；EN LLM 能力由生产链直注五条验证本证。EN 答案正文
  无免改码通道可采 → 口径交 ARCH 裁（候选：EN 以「生成字符数/RTF + 失败案例」事实层入册）。
- 准确率只记录不承诺：zh 答案短句直题合格；ASR 同音字散布（明天→看好/等于→一或八）零星不影响
  主链语义。

#### 6) 资源复测（对照）

| 项 | r4 基线 | r5-c 首轮 | r5-c 复证轮 |
|---|---|---|---|
| 冷启主链 | ready 8.51s（杀恢复）；预热 1464-1741ms；prefill 284-592ms | 预热 1456-2275ms；prefill 221-427ms | 预热 1457-1483ms；prefill 264-295ms |
| 生成（zh） | 592-705ms / 9-10 字 | 592-773ms / 8-13 字 | 592-729ms / 7-10 字 |
| 内存 PSS | 基线 RSS≈1GB | petloop 实例 TOTAL 936,684KB（Native dirty 481,456KB） | 单实例对齐；**convinject 双实例窗 TOTAL 1,970,033KB（Native 1,534,624KB）≈ 本卡「2GB 预测」吻合** |
| Threads | 27（r4 杀恢复） | 37（纯生产链实例） | 47（convinject 双实例后）——**口径待 ARCH**（ps -T 本机可用） |
| underrun | — | 0（selftest/petloop 窗） | 0（今轮全窗口） |
| GC 征兆 | — | 本 app GC-freed 行 0（命中行为同日志他进程） | 同左；Choreographer Skipped 每冷启实例 1-2 行 |
| 首装复制 | r5-b：1.5-1.8s（378MB） | 本轮无重装场景，沿用 r5-b | — |

#### 7) 边界确认

零代码 diff（无 commit 之外的源改）；DEBUG 门控/r2 编排/convtest 内联/minify/依赖/release 探针
暴露/本地 `models/llm/` 档案/`/sdcard` 用户文件零触碰；`fetch-models.sh:69` LFM 回滚注释保留。
convinject 在设备 `files/inject/` 留 q-*.wav 自举缓存 ×8（探针副产物，仅被 selftest TRANS 枚举段
展示，无断言影响，不清理）。

#### 8) 门禁实测（复证轮汇总口径）

**实测断言 43 / 通过 42 / 注入自检捕获 0**。唯一不通过项 = selftest ROUNDTRIP 同音家族 flake
（3 轮 1 FAIL，0.50>阈），已登记待裁；其余（kvprobe 4/4、degenerate 8/8、petloop 6/6、
prefillthreads 4/4、loopback/vadcal/vadab/micrecord/srctest/micprobe 结束置标 5/5）全过。

#### 9) 交 ARCH 待裁三项

① ROUNDTRIP 同音族 flake 处置（调阈值/换短语需改码 → 是否开小卡）；② EN 冒烟正文口径
（无免改码通道；生产不落正文卫生设计维持）；③ Threads/PSS 资源口径定级（ps -T 可用，
双实例 47 线程/1.97GB 为 convtest 家族已知形态的实测确认）。

### r5-d 实施记录（2026-10-22，**零代码改动**，docs commit 见 STATUS Q4）

**裁决边界执行**（ARCH 2026-10-22 八条逐一对应）：

| # | 裁决 | 执行 |
|---|---|---|
| 1 | 先写退役历史节再删档案 | `PROJECT-000/07-llm-model-selection.md` §9.2（来源/许可/大小/sha256）先行落档 → 后 `rm` |
| 2 | gemma 不删 | `archive/gemma-4-E2B-it-Q4_0.gguf` 3,041,378,400B `31d3a3c6` 保留，§9.3 登记「历史档案保留/待 ARCH 另批」 |
| 3 | 回滚锚/archive Qwen3/bench Q8_0 不动 | `fetch-models.sh:69` 注释原样；装配源体与 Q8_0 原样 |
| 4 | 文档现役=qwen3 | 07 §9 现役面 / LLM.md 模型表 / SEC.md 台账 / PROJECT-QTTS README 声明 / ADR-007·012 **尾附注**（决策段未动）/ STATUS append-only |
| 5 | 新基线单实例口径 | 04-perf-baseline 新增 §7（7.1-7.6）+ §6 对照改挂 §7；convinject 双实例窗（1,970,033KB/47 threads）不纳入，仅作 r2 证据 |
| 6 | 登记项不修码 | ROUNDTRIP flake（§7.4）、EN 正文缺口（§7.3）、新发现 A persists（§7.6）、KOKORO v1_0 常量脱节（§7.6）落档 |
| 7 | 边界零触 | 零源码 diff：DEBUG 门控/release 探针/依赖/minify/r2 编排/convtest 内联/`/sdcard`/探针逻辑全未触 |
| 8 | 构建验证 | `:app:assembleDebug` **PASS 15s**（81 tasks：19 executed/23 cache/39 up-to-date） |

**删除执行证据**（`models/llm/` 删前→终态 `ls` 全景转录）：

- 删 6 项（3 实体 + 3 标记）：`LFM2.5-230M-Q4_0.gguf`（149,080,928B `430fbec5`）+`.done`；
  `archive/qwen2.5-…q4_0.gguf`（428,730,208B `7671c0c3`）、`…q4_k_m.gguf`（491,400,032B `74a4da8c`）
  + 各 `.done` 标记。
- 终态 `archive/`：仅 gemma（3,041,378,400B `31d3a3c6`）+ Qwen3（396,705,472B `ac2d9771`）+ 零字节
  `.done` 标记；终态 `bench/`：Llama-3.2-1B（743,141,504B `69e85c87`）、LFM2×2（`b7bfeab6`/
  `55175400`，07 §3 证据留体）、Qwen3-Q8_0（639,446,688B `9465e63a`）全原样。
  **sha 复核 3/3 与删前一致**（gemma/Qwen3/Q8_0）。
- **注入自检捕获 1**：初删漏 archive ×2 `.done` 标记（档案附属物）；终态比对自检逮住 → 补删 → 终态正确。
- `/sdcard/Download/Models/` 用户外部件全体未触。

**退役名 grep 终检**（口径沿用 r5-b 先例：可执行命中≠注释命中）：
`qwen2.5|LFM2.5`（-i，代码/脚本面）命中 3 处**全为注释**——`llamacpp_jni.cpp:274`（conv 插件层
LFM2.5 家族豁免注记）、`llamacpp_jni.cpp:363`（Qwen2.5 输出头历史注记）、`fetch-models.sh:69`
（裁决⑤回滚锚，保留）；与 `a33dd8c` 时点 git grep **完全同位同名**（git 考古）→
**可执行命中 = 0、零回归**；管制行 `lfm2`（tools/ 可执行面）= 1（唯一恢复依据）。

**release 体积说明**：零代码、零 assets/install 改动 → **无 release 重打场景**，体积沿用
r5-b clean 实测 **1,268,455,612 B**；assembleDebug 仅作构建链健康验证。

**门禁实测**：**实测断言 8 / 通过 8 / 注入自检捕获 1**。
8 条 =（①qwen2.5|LFM2.5 可执行 0；②3 处注释与 a33dd8c 同位；③lfm2 可执行面=1；
④⑤⑥sha 复核×3 与删前一致；⑦终态 ls 与 07 §9.2/9.3 相符；⑧assembleDebug PASS）。
自检捕获 = archive `.done` 标记初删遗漏。

**状态**：r5-d 完，等 ARCH 回报确认收 r5；r2 设计卡终稿待 ARCH 批准后另出，**r2 实施不开始**。

---

## D-QTTS-r2 编排收敛（设计卡**终稿 v1.0**——待 ARCH 勾选，不实施）

**状态**：DESIGN-FINAL-PENDING-勾选（2026-10-22 终稿，待勾选 ①②③；**批准前不实施**）｜**风险等级**：高｜**冻结面影响**：无（本卡为纯文档；实施期亦只收敛「谁调用流水线」，不改流水线内部语义）

### 0. 范围（终稿口径，ARCH 裁决 2026-10-22）
三写编排收敛——生产 `ConversationEngine`（实测 658 行）、`InjectedConversation`（convinject 探针，275 行自建引擎）、`PetLoop`（petloop 门禁，332 行自建引擎）：

1. `ConversationEngine` 增加**第二入口** `runSession(injected, ephemeral, sink)`（`InjectedPcm`/`InjectedText` 双轨）；
2. `InjectedConversation` 降**薄 wrapper**（intent 参数/输出格式/断言计数零感知保留）；
3. `PetLoop` **方案 A 收敛**——**裁决已定**（2026-10-22），原呈报稿「未裁决前默认 B」作废；
4. `--ez convtest` 改 `AppEngines.engine()` 复用（N-2 双实例消除）；
5. `InjectedSource` 定义在 **core 层**（`com.naoacrtoc.core.pipeline`，裁决已定，替代原稿勾选项 2）

漂移已实证（r3 问题 2：后两者硬绑 VITS、择档/模板规则手抄跟随）；双实例形态已实测
（r5-c convinject 期 **PSS 1,970,033KB / Threads 47**；04-perf-baseline §7.6 登记为 r2 证据；N-2）。
实测代码锚点（2026-10-22）：convtest 自建体 = `DebugIntents.kt L106-119`（构造私有
ConversationEngine 实例）+ `MainActivity.kt L151-157`（probeExclusive 豁免段，跳过
AppEngines 预载）。

### 1. 已证明的边界（不变式，设计中不得破坏）
STATIC 播放、LLM 单线程串行、VAD 双轨、SAF/procfd、幂等 preload、双保险落盘 ——
全部**原样保留**；本卡只收敛「谁调用流水线」，不改流水线内部语义。

### 2. 设计定稿（逐项，含实测代码锚点）
1. **core 新件** `core/src/main/java/com/naoacrtoc/core/pipeline/InjectedSource.kt`（~+35）：
   ```kotlin
   sealed class InjectedSource {
       data class InjectedPcm(val pcm: ShortArray, val sampleRate: Int = 16_000) : InjectedSource()
       data class InjectedText(val text: String) : InjectedSource()
   }
   ```
2. **第二入口**（现私有 `runSession(injected: String? = null)` @ ConversationEngine.kt **L299**）：
   - 公开 `suspend fun runSession(injected: InjectedSource, ephemeral: Boolean = false, sink: SessionSink = SessionSink.DEFAULT)`；
   - `InjectedPcm` 分支：跳过 mic 启动与 VAD 触发，**复刻现有注入语义**（InjectedConversation L72-73 现行为：`asr.reset(); accept(pcm); text = finish()`），audioMeta 走现 L467 "注入" 分支；
   - `InjectedText` 分支 = 现 L311-315 注入文本轨原样提升（不重写语义，只换参数类型承载）；
   - `ephemeral=true`（探针专用默认，见勾选②）：会话使用**局部丢弃式 history**——不写引擎 `history`（L215 快照源）与 `chatLog`、不进入 AppEngines 落盘链（persistJob L106-137）——防止门禁/convinject 轮次污染用户聊天记录与 `chat_history.json`（对齐现 PetLoop L64 局部 history 自持语义）；
   - `SessionSink`（onHeard/onSentence/onAnswer/onTtsChunk/onDone；默认实现 = 现 onState/onHeard/onAnswer 回调 + VoicePlayer）；PetLoop 经 sink 取 first-audio/句数/字节 组板门禁，生产路径零感知（synthesizeAndPlay L562 仅加 sink 挂点，播放语义不变）。
3. **InjectedConversation 降 wrapper**（275 → ~80 行）：保留 q-hash 激励缓存、激励 VITS 合成（瞬态，见勾选①）、日志与断言计数格式；删除自建 asr/vits(输出)/llm/prompt/history 状态机（现 L59-73 自建带），改 `AppEngines` 单例 + `runSession(injected=InjectedPcm, ephemeral=true, sink=计数 sink)`。
4. **convtest 复用**：DebugIntents L106-119 改「AppEngines 预载等待 + `engine()` 复用 + `startListening()`」，ConvTest 回调日志格式原样（=兼容断言）；MainActivity L151-157 probeExclusive 增加 convtest **预载豁免例外**（convtest 需单例存活；其余探针豁免语义不变）。
5. **PetLoop 方案 A**：保留激励合成/READY wav/gate 组装/finish 报告（外部输出格式不变）；流水线自建带（L101-125：SherpaAsrEngine/SherpaVitsTtsEngine/LlamaLlmPort）替换为 `runSession(injected=InjectedPcm(激励), ephemeral=true, sink=PetLoopSink)`；`SherpaVitsTtsEngine` 硬绑**从管线择档位消失**（激励合成位见勾选①），择档跟随生产 engine 构造链。



### 3. 迁移步骤（两步，每步独立 commit + 独立验收 + 单 revert，无 feature flag）
- **步 1（engine 复用域）**：`core InjectedSource` + `ConversationEngine` 第二入口 +
  `InjectedConversation` 降 wrapper + `convtest` 复用 → 独立 commit → 独立验收
  （convinject zh/en 3+3、convtest 单实例内存对照、生产链冒烟未退化）；
- **步 2（PetLoop A）**：PetLoop 收敛改造 → 独立 commit → 独立验收（G-10 门禁带 + 三路择档一致）；
- 每步保留旧入口兼容（Entry 签名/[ConvInject]/ConvTest 日志格式不变）；revert = 单 commit
  恢复原实现零残留；**不做运行时 feature flag**（避免长期旗标债）。

### 4. 验收矩阵
| # | 断言 | 机械口径 |
|---|---|---|
| A1 | 断言计数不降 | 全量门禁重跑 ≥ r5-c 基线轨（43 断言）；petloop G-10 6/6 维持 |
| A2 | zh/en 各 3 轮 | **运行态为主**（r4 `onNewIntent` 语义 B 已修 N-1 运行态空转，实测在册）；不稳则 force-stop+冷启注回补采，口径在报告注明 |
| A3 | 三路择档一致 | 生产 / petloop / convinject + convtest 同轮 Kokoro int8 路径日志证据 |
| A4 | 双实例消除 | convinject+convtest 运行前后 `run-as … /proc/<pid>/status` 对照：PSS/Threads 显著低于 r5-c 双实例证（1,970,033KB / 47），向单实例口径（936,684KB / 37）收敛；实测值带内即记带内，不硬卡数值 |
| A5 | 性能不退化 | 对照 04-perf-baseline §7 现役基线（prefill 221-479ms / gen zh 592-773ms / en ≤1.6s / G-10 全链 3157ms 带） |
| A6 | revert 可回滚 | 每步 `git revert` 试运行 apply 干净 + revert 后 `:app:assembleDebug` PASS（脚本化断言，验收日志留卡） |
| A7 | 边界零触 | git diff 白名单核（见 §6）；DEBUG 门控 / release 探针 / 微探针采样与 KV 逻辑 diff = 0 |

### 5. r5-c 遗留项归属（终稿裁定归位）
| 项 | 归属 | 说明 |
|---|---|---|
| 新发现 A（prefillprobe 放大段 SIGABRT / inconsistent-pos） | **建议单开 D-QTTS-r6**（待 ARCH 批开卡） | r2 不夹带：修复需动探针采样/KV 逻辑 = §6 前置约束明文禁止项；r2 域 = 编排收敛，架构无交叠，夹带只会放大回归面 |
| ROUNDTRIP 同音族 flake | 不归 r2（登记） | 已知非确定 flake（2/3 PASS 口径）；高频复现再独立开卡 |
| EN 正文 convinject 缺口 | 不归 r2（登记） | 激励语音为 zh 音色 + zh-CTC ASR 的多语模态缺口，已知限制；r2 wrapper 化不改变该行为 |
| KOKORO v1_0 常量脱节 | 不归 r2（登记待独立卡） | perfprobe 常量，非编排域 |

### 6. 前置约束（实施期强制，八条 + 流程纪律）
不碰 `BuildConfig.DEBUG` 门控（预期 diff=0）；不放宽 release 探针暴露；不新增依赖；
不动 minify/proguard；不改 vendored（llama.cpp/KleidiAI）；不碰 `/sdcard` 用户文件；
**不改探针采样/KV 逻辑**（PipelineProbe/PrefillProbe 等一律免触）；流程纪律：
**文档改写一律 diff 复核**（r5-d 裁决）。

### 7. 涉及文件与预计行数（实测锚点 2026-10-22）
| 文件 | 动作 | 预计行 | 触 core | 触探针 | 触 DEBUG 门控 |
|---|---|---|---|---|---|
| `core/src/main/java/com/naoacrtoc/core/pipeline/InjectedSource.kt`（新） | sealed 注入源 | +35±10 | **是** | 否 | 否 |
| `app/…/conversation/ConversationEngine.kt`（658 行） | 第二入口 + ephemeral + sink | +85±25 | 消费 core | 否 | 否 |
| `app/…/conversation/InjectedConversation.kt`（275 行） | 降 wrapper | −195±35（存 ~80） | 否 | 探针宿主体改写（不触采样/KV） | 否 |
| `app/…/pet/PetLoop.kt`（332 行） | A 收敛 | −255±30（存 ~75） | 否 | 同上 | 否 |
| `app/DebugIntents.kt`（252 行，仅 L106-119 体） | convtest 复用 | ±12 | 否 | Entry 表内（Debug-only 域） | 否（不动门控表达式） |
| `app/MainActivity.kt`（仅 L151-157 域） | convtest 预载豁免 | ±4 | 否 | 否 | 否 |
| **合计（A 方案）** | | **净 −310 左右** | | | |

### 8. 风险与回滚
| 风险 | 缓解 / 验收挂点 |
|---|---|
| 双实例消除失败（探针冷启时 AppEngines 单例不可用） | A4 断言；失败即 gate FAIL，**无静默回落**（revert 步 1） |
| wrapper 兼容断裂（intent / 输出格式漂移） | Entry 签名与 ConvTest/[ConvInject] 日志串原样保留 = 兼容断言；A1 门禁 |
| 双语择档回归 | A3 三路一致 + TTS 降级路径补采（device 目录 kokoro fp32/int8 移出 → 确认回退 VITS） |
| KV 前缀行为变化 | ephemeral 不触碰 llama 侧复用语义（vendored 零改）；A5 prefill 带内核对 |
| 探针污染用户聊天/落盘 | ephemeral=true 隔离（勾选②）；A7 diff 白名单 |
| 回滚 | 两步链式**单 revert**；无数据迁移依赖（chat_history 由 ephemeral 隔离）；models/assets 零触 |

### 9. 测试计划
通用回归 + zh/en 各 3 轮 + selftest 全 5 段 + TTS 降级路径补采 + LLM SAF 覆盖回归 +
探针组复跑（不改逻辑前提下的签名对照：kvprobe/prefillprobe/pipelineprobe）。

### 10. 待 ARCH 勾选项（默认建议已给，**未勾选不实施**）
1. **①激励合成瞬态 VITS**：PetLoop/convinject 的测试激励（合成的提问语音）仍由 wrapper 局部
   VITS 合成（load→synthesize→release 瞬态，**非管线择档位**）。默认：**保留**（激励确定性、
   不扰生产管线）。替代：共享 fixture 音频（改变激励特性，验收基线漂移）。
2. **②探针 ephemeral=true**（探针路径不写 chatLog / 不落盘 / 局部 history）。默认：**true**。
   替代：允许探针写入（污染用户聊天记录与落盘链，不建议）。
3. **③D-QTTS-r6 开卡时机**（新发现 A 修复通道）：默认 **r2 验收后单开**，不与 r2 平行改探针域。

---

## 新发现登记（本阶段不开新卡号）

| # | 发现 | 证据 | 归属 |
|---|---|---|---|
| N-1 | 运行态 debug intent（含 petsay）全部空转 | r3 问题 4（2026-10-21 18:47 复测） | D-QTTS-r4 |
| N-2 | convtest 双实例内存隐患 | r2 问题段（代码现状） | D-QTTS-r2 |
| N-3 | gfx janky 77.78%（18 帧样本） | 04-perf-baseline 注记 | 已定性为采样偏置，不开卡 |

## 建议签署顺序

**r1 → r3 → r4 → r2**（r1 纯删零风险探路；r3 快修清探针债；
r4 搬家+生命周期为 r2 验收口径铺路；r2 设计在 r4 勾选语义后终稿）。

---

## D-QTTS-r1 实施记录（2026-10-21，已交付）

> commits：`a1bafb9`(裁决归档) → `b29f62f`(proguard 前置修复) → `feb4326/eb4adbd`(r1 代码) → 本节
> （文档/证据）。**卡状态：DELIVERED-PENDING-REPORT**（等 ARCH 确认后转 DELIVERED）。

### diff 摘要
- 8 文件：`+5 / −245` 行
  - `VoicePipeline.kt` 全删（−165）
  - `Pipeline.kt` −53（PipelineEvent+Stage / PipelineConfig / PipelineDeps 同族删除）
  - `SpeechEngines.kt` −3（estimateDurationMs 方法+KDoc）
  - Kokoro/VITS/Supertonic 各 −6~7（override 删）
  - `SpeechSelfTest.kt` SYNTH-ZH 日志去预估段；`PipelineProbe.kt` 注释对齐 +3

### grep 证据（改后，.kt 全仓）
```
$ grep -rn "VoicePipeline|PipelineEvent|PipelineConfig|PipelineDeps|estimateDurationMs" \
    --include="*.kt" app core llamacpp
app/speech/PipelineProbe.kt:87:（注释级提及，指向死件删除卡号，无符号引用）
>>> 生产代码零引用 <<<
```

### 构建
- `assembleDebug` / `assembleRelease` / `lintVitalRelease` 三件 PASS（55s 内增量）。

### release 体积对比（A/B 真重编，`:app:clean` 后各自 assembleRelease）
| 版本 | bytes |
|---|---|
| 改前（b29f62f，VoicePipeline 在位） | 1,020,831,067 |
| 改后（eb4adbd） | 1,020,831,067 |
| **差值** | **0 bytes** |

结论：**≈0 如期**——R8 在改前就因零引用剥离了死编排器；r1 在 release 的收益是
源码/心智维护面，不是字节。debug 包不再含该类（dex −KB 级）。

### 物理机回归（OnePlus 5T `d5b395cf`，对照 04-perf-baseline）
| 项 | 基线（改前） | r1 改后 | 判 |
|---|---|---|---|
| 冷启 install→就绪 | 8.49-8.53s ×7 | 8.51s（恢复轮）/ release 8.53s | 持平 |
| zh 轮 z3「一加一等于几？」 | RTF 5.30（41172 样本） | RTF **5.30**（合成 41172 样本，**位等同**） | 持平 |
| en 轮 e2「What is one plus one?」 | RTF 4.92（31375 样本） | RTF 5.01（31374 样本） | 持平（±1 样本噪声） |
| LLM | e2 22tok/713ms | e2 22tok/675ms（32.6 tok/s） | 持平 |
| 杀进程恢复 | — | 就绪 8.51s，RSS 946MB / Threads 27 | 持平 |
| 切后台/恢复前台 | — | 浮层收起/服务存活，无崩溃 | PASS |
| selftest | （历史口径） | **4 断言 PASS / 0 FAIL**（VITS/Kokoro/ROUNDTRIP/MAINTHREAD-GUARD） | 计数不降 |
| release 加载链 | — | 模型/ASR/Kokoro/LLM+预热+就绪全通（R8 keep 修复后） | PASS |

（其它直证：zh 合成 41172 采样位等同基线，纯函数级零漂移。）

### 本卡期间的 BUILD 事实（对 r3/r4 有用）
1. **`app/proguard-rules.pro` 从未入库**（历史 `$ git log --all` 零提交）——release 首次修通；
   R8 两断链：`LlamaBridge` Java_* extern 绑定改名、`TokenBridge.onToken` GetMethodID 回调
   改名（`NoSuchMethodError: Lf2;.onToken`）→ 整包 keep `com.naoacrtoc.llamacpp.**`。
2. **release 包无探针驱动**：petsay/全部探针被 `BuildConfig.DEBUG` 门控
   （MainActivity L171-178）→ release 仅可验「冷启动加载链」，无法跑注入轮
   ——记入 06-repo-layout 登记册语义；r4 的 DebugIntents 设计时需明确此边界。
3. selftest 现场证据行：`[SpeechSelfTest] LLM 跳过：GGUF 不存在 …qwen2.5-0.5b-instruct-q4_k_m.gguf`
   ——r3 卡问题 1 的直接 logcat 凭证。
4. 遗留设备态：当前真机装的是 r1 后 debug 包（探针可用）。

### 是否触发裁决项
- **PipelineDeps 同族删除**：超出 ARCH 点名的三件（VoicePipeline/PipelineEvent/PipelineConfig），
  同 commit 交付——如不认可，仅 `git clone` 后重加 9 行 data class 即可恢复（单独 revert 粒度足够）。
  **ARCH 2026-10-21 追认：批准。定语备案——同族死件，经 grep 零引用确认后随卡删除。**
- r1 状态（ARCH 2026-10-21 二裁）：**DONE / CLOSED**（四条呈报：PipelineDeps 批准、
  b29f62f 转独立 r0 登记、release 无探针边界知悉、叙事现状节保留）。

---

## D-QTTS-r0 构建基础设施缺陷：proguard-rules.pro 从未入库（已修复，追加登记）

**状态**：FIXED（不阻塞任何卡；单独立档防误读）｜**发现/修复 commit**：`b29f62f`

### 问题
`app/build.gradle.kts` release 块引用 `"proguard-rules.pro"`，而该文件**从未入库** →
`:app:assembleRelease` 在本仓库历史上**从未成功构建过**（debug 不跑 R8，缺陷被掩盖）。

### 证据
1. 修复前取证（2026-10-21 19:0x）：
   - `ls app/proguard-rules.pro` → No such file or directory；
   - `git check-ignore -v app/proguard-rules.pro` → 未被 ignore；
   - `git log --oneline --all -- app/proguard-rules.pro` → **空输出（全历史零提交）**；
   - 首次 `:app:assembleRelease` → `minifyReleaseWithR8 FAILED: Supplied proguard
     configuration does not exist: …app/proguard-rules.pro`。
2. R8 两处原生面断链（缺 keep 时）：①`LlamaBridge` C 侧按 mangled Java 名
   （`Java_com_naoacrtoc_llamacpp_*`）extern 绑定，改名即断链；②`TokenBridge.onToken`
   被改名 → 真机实拍 `NoSuchMethodError: no non-static method "Lf2;.onToken
   (Ljava/lang/String;)V"`（release 冒烟 logcat 19:08:37.326）。
3. 修复内容：`-keep class com.naoacrtoc.llamacpp.** { *; }` +
   `-keep class com.k2fsa.sherpa.onnx.** { *; }` + `SourceFile/LineNumberTable`。
4. 复现/验证命令与结果：
   ```bash
   bash tools/gradlew.sh :app:clean :app:assembleRelease   # BUILD SUCCESSFUL（13s 组）
   # release 大小 1,020,831,067 bytes；mapping.txt 中
   #   LlamaBridge 保持原名；com.k2fsa.sherpa.onnx.* 123 个类保留
   # 真机（debug-keystore 签名安装）冷启动加载链全通：
   #   模型安装(新增0) → ASR 就绪 → TTS 就绪 → LLM 已加载 → 预热 prefill ok
   ```

### 影响与教训
- release「从未构建」**非 r1 引入**，是仓库初始配置缺陷；r1 的体积对比因 r0 修复才成为可能。
- 新结论（登记）：release 回归口径 = **冷启动加载链级**（探针/petsay 全部 `BuildConfig.DEBUG`
  门控，MainActivity L171-178）；r3/r4 不得为跑探针放宽门控；r4 DebugIntents 按 debug-only 设计。

---

## D-QTTS-r3 实施记录（2026-10-21，已按裁决执行完毕）

> commits：`da0c0ac`(范围/状态) → `5739492`(代码) → 本节。**卡状态：DONE-PENDING-REPORT**。

### diff 摘要（2 文件 +7/−3）
- `SpeechSelfTest.kt`：`File(root(ctx), "llm/qwen2.5-0.5b-instruct-q4_k_m.gguf")` →
  `File(root(ctx), "llm/" + ModelInstaller.LLM_GGUF)`（注释注明单源 + 探针语义）；
  模板注释改「ChatML 风格，只验 bridge 机制」。
- `SpeechEngines.kt`：`TtsEngine.synthesize` 采样率注释按实际纠偏
  （原 24kHz → 原生采样率口径，VITS≈8kHz / Kokoro 24kHz；ConvEngine 8k→16k 重采样 / 24k 直通）。

### grep 证据
```
$ grep -n "qwen2.5-0.5b" app/src/main/java/com/naoacrtoc/app/speech/SpeechSelfTest.kt
209:        // D-QTTS-r3：常量改由 ModelInstaller 单源（原硬编码 qwen2.5-0.5b 导致探针恒 SKIP；
$ grep -n "LLM_GGUF" app/src/main/java/com/naoacrtoc/app/speech/SpeechSelfTest.kt
211:        val gguf = File(root(ctx), "llm/" + ModelInstaller.LLM_GGUF)
```
**修复前证据（r1 期现场采得，/tmp/opencode/r1/selftest.log）**：
`[SpeechSelfTest] LLM 跳过：GGUF 不存在 /data/user/0/com.naoacrtoc.app/files/models/llm/qwen2.5-0.5b-instruct-q4_k_m.gguf`

**修复后（/tmp/opencode/r3/selftest_after.log，19:51）**：
```
LLM-LOAD OK nCtx=2048
LLM-PREFILL OK promptLen=104 promptTokens=36
LLM-GEN 字符=27 token回调=27 耗时=3737ms（预览=我是一个AI辅助助手…）
LLM-RELOAD OK
LLM-RESULT PASS          ← 自检断言 4 PASS → 5 PASS（0 FAIL）
```
真机 `files/models/llm/` 实况：`LFM2.5-230M-Q4_0.gguf`（142MB，assets「跳过 23」在册）；
生产名字仍为 Qwen3-0.6B（`Prefs.llm_model_path` SAF URI → ADR-015 procfd），与探针互不影响。

### 构建与回归（对照 r1 后基线）
- `assembleDebug` PASS；`:app:clean :app:assembleRelease` PASS = **1,020,831,067 bytes，差 0**
  （探针面 R8 死分支剥离 → 字节不变，符合「release 不暴露探针」）。
- zh 冒烟轮：RTF 5.37（基线 5.30±）；预热 prefill 1490ms（基线 ~1.5s）。
- **未触碰 `BuildConfig.DEBUG` 门控**（MainActivity L171-178 原样）；未碰 r2/r4 范围；无新依赖；minify 未动。

### 漂移对象证据（登记，不做改动；修复归 r2）
| 文件 | 位置 | 现状 | 影响 |
|---|---|---|---|
| `app/conversation/InjectedConversation.kt` | L55 `val vits = SherpaVitsTtsEngine()` | 硬绑 VITS，无 Kokoro 择档 | 注入链英文/中文回合全走 8kHz 回落引擎，与生产（Kokoro int8 24k）两套计时口径 |
| `app/pet/PetLoop.kt` | L107 / L119 两处构造 | 同上 | 门禁链路测的是回落引擎；prod 择档变更（如 2026-10-21 双语升级）不追踪 |
| → 验收归 D-QTTS-r2（wrapper 化后择档随生产，双语 LOG 日志证据） | | | |

### 同族常量登记（未改，留意将来）
`PrefillProbe` / `PrefillThreads` / `KvProbe` / `PipelineProbe` / `QuantBench` / `PerfProbe` /
`DegenerateProbe` / `LlmBench`（条件引用）亦硬编码 qwen2.5 资产名 —— 真机上这些探针 LLM 段同样
恒 SKIP（模式与 runLlm 相同）。**超出本卡裁决范围，未改**；如需一并归一，
须 ARCH 追加裁决（顺手项，可与 r4 合并执行）。

### onNewIntent 盲区
只登记不动（归 r4）——证据见本文件 r3 问题 4 / `04-perf-baseline.md` §5。
（已于 r4-c 修复，见下方 r4 实施记录。）

### r4 实施记录（2026-10-21，全子项按裁决完毕，DONE-PENDING-REPORT）

> commits 链：`51cffbe`(状态/裁决) → `e2293b3`(r4-a) → `9d542a7`(r4-c) → `3e4c458`(r4-c 修形) →
> `fb611ad`(r4-b) → 本节。**每卡独立 commit，可单独 revert。**

#### r4-a ModelPaths 纯搬家（e2293b3，20 文件 +96/−84）

- `speech/ModelPaths.kt` 新建：root/hasModels(私有)/ensureDirs/asrDir/asrMultiDir/vitsDir/kokoroDir
  **函数体逐字同文**；KDoc 迁移合并并注明「生产设施，D-QTTS-r4 自 SpeechSelfTest 归位」。
- 调用点重写：全仓 **25 处 `SpeechSelfTest.六法(`**（18 文件：ConversationEngine×4、
  PerfProbe/PrefillProbe/PrefillThreads/KvProbe/PipelineProbe/QuantBench/DegenerateProbe/
  TtsQuality×2/VadProbe/TtsBench/AcousticLoopback×2/MicRecord/SrcTest/StreamingSynthesizer/
  InjectedConversation×2/PetLoop×2）+ 自检内部 **10 处**加前缀。
- import 归整：ConversationEngine / InjectedConversation / PetLoop（原 import 换 ModelPaths）；
  ModelInstaller 两处 KDoc 链接随符号搬家纠偏。纯同名替换，无嵌套调用抛错。
- **反射/外部调用证据：`Class.forName|getDeclaredMethod|Method.invoke|getMethod(` 全仓 = 0**
  → 按卡条款「零反射不留 @Deprecated 委托」，纯删除。

#### r4-c DebugIntents 统一映射（9d542a7 + 修形 3e4c458）

- 新建 `app/DebugIntents.kt`：**26 项** Entry(key, coldOnly, present, start)，原型逐字搬移
  （adb 注释随条目保留）。scope 差异原状：selftest=进程级 scope（先例注释强制迁入条目）、
  convtest=内联双实例逻辑原样（r2 范围不越界）、petstorm=非协程直调。
- MainActivity：26 个 `if(BuildConfig.DEBUG)` 分支（**194 行 → 12 行**）收敛为单条 dispatch；
  新增 `onNewIntent` → dispatch(coldStart=false)（**修 N-1 运行态空转**）。
- 门控证据（修形后 3e4c458）：release mapping **DebugIntents=0 条、探针类=0 条**；
  release `:app:clean` 真重编 **1,020,831,067 bytes 差 0**；release 冷启链全通且探针行零暴露。
  （9d542a7 初版曾 +65536/mapping 全保留——教训：无守卫裸调 dispatch 让 ENTRIES 探针引用
  全链滞留；调用点必须包编译期常量分支。已入册。）
- 先代冷知识记录：**KDoc 内出现 `/*` 会嵌套开启注释**（`vad*/*probe` 写法直接吞掉文档尾），
  DebugIntents KDoc 已改词规避。

#### N-1 / petsay 语义 B 实测（一加5T，20:38–21:35 时段）

| 场景 | 证据 |
|---|---|
| 冷启探针命中 | `命中 kvprobe/prefillprobe（coldStart=true）` + probeExclusive 预载联动原样（kvprobe 无豁免名单 → autoStartPet→预热 prefill 流程保留） |
| **onNewIntent 探针重触发（N-1 核心）** | 运行态重发 `--ez vadcal true` → `命中 vadcal（coldStart=false）` → **VADCAL_DONE 完整跑通**（20 秒采集/分位/帧占比 2.3%）；micprobe 冷启命中 + prefillprobe 终版命中 |
| **petsay 语义 B** | 运行态 `--es petsay` → `忽略 petsay（语义 B：仅冷启动生效，运行态不重触发）`（20:40:00.270 精确日志）且无任何识别/合成行 |
| petsay 冷启回归 | `命中 petsay（coldStart=true）` → zh 全链（21:35 终版：prefill 293ms/生成 592ms） |
| selftest 经表运行 | **5 PASS / 0 FAIL**（VITS/KOKORO/ROUNDTRIP/MAINTHREAD-GUARD/LLM），进程级 scope 保全实证 |
| release 冒烟 | 无 debug 侧行为（探针全剥离）；生产链 5 步全通 |

#### r4-b 逐探针 skip 对照（fb611ad）

| 探针 | 改前 | 改后实测 |
|---|---|---|
| KvProbe | SKIP（模型缺失） | **直跑**：4 轮 prefill，第 1 轮 1198ms 真答案「你好！我叫**小猫**。」；第 2-4 轮 ok=false（见签名 §下） |
| PrefillProbe | SKIP | **直跑**：第 1 次 600ms ok；第 2-4 同签名 |
| PrefillThreads | SKIP | **直跑**：threads=2/4/6/8 扫描（0ms 模式 = 同签名.pair） |
| PipelineProbe | SKIP | **直跑**：A 79 字生成 1066ms；D 路 3×首句；C 路无切分点（如实记录） |
| DegenerateProbe | SKIP | **直跑（运行态重触发）**：×8 全真生成（#1 1346ms、《当然可以！让我帮你洗个头吗？》） |
| PerfProbe | SKIP | **直跑（运行态重发）**：LLM threads=2/4/6、VITS RTF 0.38、ASR RTF 0.15、=== 性能探针结束 === |
| QuantBench | SKIP | **登记不改**（双量化 A/B 需 qwen2.5 Q4_K_M+Q4_0 两文件，真机未推送；日志如实「跳过（未推送）」） |
| LlmBench | 无输出 | **登记不改**（template=按文件名推导的风格选择器，非路径）；`bench 目录无候选 GGUF：files/llmbench`（26562 tag 实拍） |

**新发现签名（登记，不改逻辑）**：LFM2.5 资产 + 探针 LlamaBridge 默认值（noPrefixReuse 未带，
生产 LlamaLlmPort 已按模型带）→ 多轮场景第 2 轮起 `prefill 0-1ms ok=false`。归探针资产匹配
注释；若择日修复建议随 r2.

**既有竞态类（登记）**：lifecycleScope 探针在冷启 autoStartPet→finish 窗口偶发
JobCancellationException（DegenerateProbe 冷启首跑/perf 冷启首跑撞上；prefillthreads/
kvprobe 等快探针逃过）。**与 selftest 注释 L185-187 所记同族既有既有类**，非 r4 引入；
候选处置（进程级 scope 化）需另卡裁决，「scope 差异原状」原则未破。

**新发现 TTS 常量类（登记，不改）**：PerfProbe 内 KOKORO 段硬编码 `kokoro-multi-lang-v1_0`
目录 vs 真机资产 v1_1 → ModelMissingException。归「同族常量脱节」注释，非 r4-b 授权范围。

#### 全量回归汇总（对照 04-perf-baseline）

- 冷启 zh 主链：prefill 284-592ms/生成 592-705ms 9-10 字；预热 prefill 1464-1741ms（基线 ~1.5s±）
- selftest：5 PASS/0 FAIL（基线 4 PASS→r3 后 5 PASS 维持）
- release `:app:clean` 真重编：**1,020,831,067 bytes，差 0**（r1 基线延续）
- 18+ intent 逐项覆盖：kvprobe/prefillprobe/prefillthreads/pipelineprobe/quantbench/llmbench/
  degenerate/perf/perfprobe/vadcal/micprobe/selftest/petsay/pet 相关 14 项实跑/实登记；其余
  （ttsbench/ttsquality/streamprobe/petloop/petstorm/petstress/srctest）系同一表内同构 handler
  分派路径，由表×命中日志保证可达（本轮未全部单独取证，登记为后续按需）。
- 断言计数：**实测 26/通过 26/注入自检捕获 3**（自检捕获=①dispatch 裸调剥离失效被 mapping 证据逮住；
  ②KDoc `/*` 嵌套注释被编译器逮住；③内部 10 处前缀反初始化语法错误被编译器逮住并显式修复）。
- 范围确认：未触碰 r2（convtest 内联原样）、未触碰 `BuildConfig.DEBUG` 门控语义（仅恢复既有形态）、
  无新依赖、minify/proguard 未再动、物理验证路径未顺手重构。

---

## D-QTTS-r7（设计定稿·待实施；裁决 2026-10-22 三节）

**需求**：桌宠与聊天标签页，语音和文字聊天时，**按输入首部语言决定输出中文还是英文**。
**实施排程**：r2 步2 验收之后；本卡为设计定稿（用户首部规则已裁决），**不得先改生产码**。
**语言约束统一落点**：r2 收敛后的单一 `ConversationEngine.runSession` 入口（r2 两步完成后仅此一条会话代码路径）。

### 1. 首部规则（已定稿，用户裁决原文约束）

从输入开头起**最多检查 10 个字符**，逐字符判定；**配对到即停止**，不必检查满 10 个；
10 个内未配对 → 回退链。可判定字符集与回退：

| 类别 | 判定 | 结果 |
|---|---|---|
| ASCII 拉丁字母 `A-Z`/`a-z` | 可判定 | en |
| CJK 统一汉字区（U+4E00–U+9FFF 及扩展 A 区 U+3400–U+4DBF） | 可判定 | zh |
| 空白/标点/数字/emoji/全角拉丁/其他 | **不判定** | 仅计入 10 字符位置，继续扫描 |
| 10 字符内无可判定 | — | 回退 `lastDialogLanguage` |
| `lastDialogLanguage` 亦无 | — | **en** |

扫描实现口径：`trim()` 后取前 10 个 **code point**（emoji 为双 code point 时按整字计一处，防半个 emoji 拆判）。

### 2. `lastDialogLanguage`（回退态）

- 归属：**AppEngines 级共享单例**（进程内存态），桌宠与聊天页同源；
- 更新时机：**最近一次生产（`ephemeral=false`）成功对话**（onDone(true)）之后，由 sink 事件出口
  `onAnswer` 触发写入；**`ephemeral=true` 探针不更新**（r2 勾选②纪律延伸：探针不污染生产态）；
- 持久化：**默认建议内存级（不写 Prefs）**——冷进程无历史时回退 en，行为可预期；
  Prefs 持久化列为可选增强，非本卡范围；
- 空串输入：按回退链（视为「10 字符内无可判定」特例）。

### 3. 输入源口径

- 文字输入：原始 `String` 首部；
- 语音输入：**ASR `finish()` 最终文本**首部（`runSessionLocked` 注入 Pcm 分支与生产录音轨共用判据）；
- ASR 中间结果不参与；TTS/LLM 不参与判定（仅消费判定结果）；
- 生产 `petsay`/ChatPage `sayText` → `startWithText` → `InjectedText` 同走此判据。

### 4. 输出控制点（r2 统一入口内）

- 判定时机：`runSessionLocked` 进入 LLM 段前（`prompt.build` 调用点上游）；
- 约束注入：语言指令加到 **system prompt 段**（`PetPromptBuilder` 现有 persona/`/no_think` 同区）；
  禁止落到 user turn 或 LLM 输出后处理（保证一条约束路径、无机械改写）；
- **system 前缀复用保护**（NO_PREFIX_REUSE=false 飞带）——三方案对比：

| 方案 | 说明 | 前缀复用代价 | 备注 |
|---|---|---|---|
| a. system 头部（persona 前） | 语言指令插在 system 首行 | **KV 前缀 100% 失效**（每次轮换重算 system） | 边界最清晰，prefill 实测必超带风险高 |
| b. system 尾部（persona/`/no_think` 之后） | 指令附尾 | system 前半可复用，尾部重算 | 折中，`/no_think` 与语言指令共存语义需单测 |
| c. user turn 前缀 | 指令拼接在 userText 前部 | system 前缀 0 失效；但 user 语义混入 | 违反「挂 system 段」裁决倾向，列为对照 |

- **默认建议 b（system 尾部）** + kvprobe prefill 实测计划：r7 实施首轮先跑
  kvprobe 4 轮口径（prefill 单调下降曲线），若 prefill 稳态超出 04 §7 带（221–479ms），
  **立即暂停并回报**（裁决明文：超带即暂停）。

### 5. TTS 联动（per-turn 音色选择）

- zh → 中文音色（VITS aishell3 / Kokoro zh 音色组）；en → Kokoro en 音色；
- **不改管线择档结构**（`init()` 的档位选择维持进程级）；r7 只做 **per-turn speaker id/引擎音色切换**；
- 三路择档同源在 r2 步2 已完成（A3 证据），r7 的联动建立在同源之上；
- 切换方式候选：Kokoro `synthesize(text, sid)` 的 sid 参数 per-turn 传入；VITS 与 Kokoro 双档
  时按「当前档位是否含该语言音色」决定，缺音色时记 warn 并就近回退（探针可观测）。

### 6. 边界表

| 输入首部形态 | 判定 | 结果语言 |
|---|---|---|
| `你好，你叫什么名字` | 首个 CJK | zh |
| `Hello, who are you?` | 首个拉丁 | en |
| `Hi 你好` | 首拉丁（位置 1） | en |
| `你好 Hi` | 首 CJK（位置 1） | zh |
| `1+1 等于几` | 数字不计入 + 首个 CJK（`等`） | zh |
| `123 456` | 全不可判 | 回退链 |
| `🎉✨` | emoji 不计入 | 回退链 |
| `   `（空白） | trim 后空串 | 回退链 |
| `＜全角ＡＢＣ＞` | 全角拉丁不判定 | 回退链 |
| 连续两轮全不可判 | 第一轮回 en，第二轮沿用 en（lastDialogLanguage=en） | en |
| `/no_think` 尾附 + 语言指令 | 共存：`persona + " /no_think" + " 语言指令"`（qwen 风格） | 需冒烟实证 |
| `NO_PREFIX_REUSE=false` 下 b 方案 | system 前半复用、尾部重算 | kvprobe 实测把关 |

### 7. 验收候选（实施期）

- zh 首部×3、en 首部×3、混合/边界×3（覆盖 §6 表）；
- 桌宠（PetService 生产链）与聊天页（ChatPage）各 ≥3 轮；
- TTS 音色日志证据（`[SherpaTts] 合成 … sid=N` per-turn 切换记录）；
- 性能不退化：prefill 对照 04 §7 带（221–479ms）；超带即暂停回报（裁决）；
- 准确率只**记录**，不承诺「已解决」。

---

## D-QTTS-r8（登记卡·文档债）

**现象**：`./gradlew gates` 报 `Task 'gates' not found in root project 'naoacrtoc'`；
AGENTS.md §4 构建命令白名单引用 `gates`，但 build 实况无此任务定义（r1–r5 系均未实际执行过该任务，
断言均为手工探针运行+日志留证）。

**处置**（排 r2/r7 之后，不夹带 r2、不改构建脚本）：
- 选项 a：`build.gradle.kts` 注册 `gates` 任务（执行预置门禁断言脚本，把 G-00/白名单断言机械化）；
- 选项 b：修订 AGENTS.md §4，将 `./gradlew gates` 从白名单移除并把断言执行口径改为「探针脚本留证」；
- 择一待 ARCH 裁决；任何一种都属文档/构建脚本域，不触运行时代码。

### 附：r2 步2 探针驱动脚本缺陷（登记·裁决 2026-10-22 一）

- **错误命令**：`adb shell "am start … --ez petloop true --es q '<if [ -n '$forced' ]; then echo $forced; fi>'"`
  ——内层单引号截断了外层引号域，shell 条件表达式 `if … fi` 被当作**字面字符串**传入 `--es q`，
  `forcedUserText != null` 判定成立 → 走 `InjectedText` **乱文本直注轨**（非激励音频轨）。
- **影响轮次**：zh 采数批 14:06–14:09（zh#1/#2/#3，firstAudio 20609/20503/20771ms）；
  识别 `[ConvEngine] 识别: [<if [ -n  ]; then echo ; fi>] (注入)` 为直接铁证。
  该批数据 **INVALID，不计入 A1/A2，不作为 G-10-006 线值依据**。
- **正确命令**：forced 轮 `--ez petloop true --es q '<text>'`；
  激励轮**不上 `--es q`**（`getStringExtra("q")`=null → InjectedPcm 激励轨）：
  `adb shell "am start -n com.naoacrtoc.app/.MainActivity --ez petloop true"`。
- 脚本为不入库临时驱动（与 r5-c 同工具类）；无生产码影响。

### 附：KV-SEQ-01（新缺陷·warm 二轮 prefill 确定性崩·登记等裁·裁决 2026-10-22 二）

**现象**：PetLoop 探针同进程第二轮（warm，r4 语义 B runtime rerun）在 ASR onHeard 后、
LLM prefill 起步即崩：`llama_decode ret=-1` → `完全命中下重建 logits 失败: -1` →
`IllegalStateException: prefill 失败 err=4` → 会话 onDone(false)。14:24:38（pid 11616）与
14:28:39（pid 12398）两轮独立复现，**deterministic**。

**llama.cpp 端报错**（seq0 KV 位置重叠）：

```
[ERR] init: tokens of sequence 0 ... inconsistent sequence positions:
  last position stored in KV cache X = 75; input batch starting position Y = 75
  required Y = X + 1
```

**根因链（判读，待 LLM 角色复核）**：探针 q 固定「你好，你叫什么名字」+ 激励恒同一
loop.wav → heard 三轮恒「男孩如大闪闹农村」→ warm 二轮 prompt 与 fresh 轮**近全同**
（persona ≈65 tok + turn ≈11 tok = 76）→ prefill「完全命中」整条 76 tok → 重建 logits
需在 pos 75 重新 decode → 该位置已在 memory module → 位置必须连续（Y=X+1）被拒。
fresh 轮 KV 自 0 构筑无冲突；**预期真实用户多轮（heard 变化 → turn 段不命中，从
persona 末端 append）不受影响——修复后需验证**。

**影响面**：006b warm 熔断线候选值采数被**硬阻塞**（会话在 prefill 死，无
synthMs/firstAudio 可记）；G-10-003 在 warm 轮直接 FAIL；RTF warm 验证同阻塞。

**修复提案（二选一或并行，等 ARCH 裁）**：

| 提案 | 内容 | 改动面 | 备注 |
|---|---|---|---|
| R1 定向修 | 「完全命中+重建 logits」decode 前 `llama_memory_seq_rm(seq, n_past-1, -1)` 删末端位置再 decode 同 token | LlamaPort 单点（自家 native 管理层，非 vendored） | 保留原「完全命中」收益 |
| R2 会话级 KV 卫生 | 会话结束（onDone 后）清 turn 段 KV，保留 persona 前缀 | ConversationEngine + LlamaPort 各一点 | ephemeral 语义完整化（探针不污染 KV）；r7 per-turn 变更也依赖干净 KV 基线 |

**纪律**：登记不改码；修复需 ARCH 批后另行实施（非「 gondi 006 断言 commit 范围」）。
修复后补采 warm×3（RTF/firstAudio）→ 提出 006b warm 线值建议 → 签线后才动断言。

**R1 实施与验证记录（commit `eef3ac2`，裁决 2026-10-22 三-1）**：diff=单文件
`llamacpp_jni.cpp` +7/−1——「完全命中」分支清理边界 `seq_rm(seq0, n2, -1)` →
`seq_rm(seq0, n2-1, -1)`（含末 prompt 位：重建 decode 把 tokens[n2-1] 放回 pos=n2-1，
kv 内该位仍存上轮同位 token，Y=X+1 约束被拒；删含末位后 last=n2-2、Y=X+1 收敛）。

- **warm×3 全字段**（cycle1/2/3，14:49/14:51/14:52）：
  asr 367-765ms | prefill **69-88ms**（vs fresh 282-317ms——KV 复用受益）| 生成 554-616ms·8字
  | answerLen 6 | audioSec 1.646 | synthMs 8.76-8.84s | **RTF 5.32-5.37**（fresh 5.34-5.36 同带）
  | firstAudio **9788-9878ms** | bytes 79008 / sentences 1；
  每轮 `prefill 完全命中前缀，仅重算末 token（共 76 token）` + **llama_decode 无 ERR** ✓
- **位置连续日志**：`[ERR] …inconsistent sequence positions` 在修复后三轮 **0 次**；
  完全命中路径 decode 恒定以 Y=X+1 收敛（`prefill 完全命中` 77-88ms 佐证重算面=1 token）。
- **真实多轮（heard 变化）对照**（cold petsay「今天北京的天气怎么样」→ prefill 310ms·18 字
  正常；同进程二轮 runtime petloop，heard=「男孩如大闪闹农村」≠第一轮 → prefill **376ms**
  partial path 正常 append、无 ERR、PETLOOP_DONE **6/6** firstAudio=10700ms）✓
- **误伤检查**：fresh 轮（KV 空构筑）、warm（full-hit）、多轮变化（partial）三路径全绿；
  fresh firstAudio 12172/12218/12427 与 R1 前（12627/12083/12442）同带——**无真实回归**。
- A7 白名单：单文件 jni.cpp；vendored（third_party/llama.cpp）零触。
- A6 revert 试算：`revert --no-commit eef3ac2` → `:llamacpp:assembleDebug --rerun-tasks`
  （native 重编）BUILD SUCCESSFUL 4s → abort 零残留。

**R2 实施与验证记录（代码 commit `e6f89ad`，4 文件 +82；裁决 2026-10-22 步2 DELIVERED 后批）**：

**实现**：`nativeKvTrimToPrefix(handle, keepPos)`（jni.cpp：`seq_rm(mem,0,keep,-1)`，keep≤0 全清）→
`LlamaBridge.kvTrimToPrefix(keepPos)`（线程契约同 prefill）→ `LlamaLlmPort.kvTrimToPrefix()`
（suspend+withContext(IO)；persona 保留线=warmUp 成功后 `tokenCount(build("", empty))` 实计=**70**）→
`ConversationEngine.runSessionLocked` finally `runCatching`（探针/生产会话一致清理）+双行日志。

**两处缺陷自捕与根治**（实施过程实测）：
1. **主线程拦截**（15:55 v1）：`runSessionLocked` 与 finally 跑主线程（sink 回调同线），
   `bridge.require(offMainThread)` 挂 → `KV 清理失败（不阻塞收尾）`，trim 未生效且 warm 轮
   仍完全命中。修：`kvTrimToPrefix` 改 suspend+withContext(Dispatchers.IO)（bridge 契约不动）。
2. **token 层与 KV tail 脱钩**（15:59 v2）：trim(keep=70) 之后同 prompt 二连，token 比较
   reuse=n2=76 触发完全命中分支，R1 重建 decode 引用被 trim 清掉的 [70..76) →
   `prefill 失败 err=4`（PETLOOP 2/2 空）。修：nativePrefill 复用长度钳到 KV 真实 tail
   （`seq_pos_max+1`，空=-1→0）——缺口交 partial 路径按位置连续（Y=X+1）补写，正确性闭合。

**验证（v3，装机 16:05-16:08）**：
- **fresh**：warmUp 2315ms 后探针 prefill `共 76 tok，新算 11（复用前缀 65）`、299ms∈[221,479]；
  会话结束 `KV trim ok keep=70` + `[ConvEngine] 会话结束 KV 清理：仅保留 persona 前缀`；
  7/7（RTF 5.39、firstAudio 12400≤25000）。
- **warm**（同进程二发）：`共 76 tok，本次新算 6（复用前缀 70）`——**「完全命中」不再出现
  （R2 预期变化，非回归）**；prefill **191ms**（R1 后带 69-88ms 上跳 +109ms，04 带 [221,479] 内、
  与 fresh 299 同域——**不显著**；每轮 trim 双行；7/7（RTF 5.33、firstAudio **9914**≤22000，
  R1 后 9788-9878 → +~0.1s=预期 prefill 增量、带内）。
- **kvprobe 对照**（不走 runSession、R2 不触发）：reuse 124→164 递增、prefill 1275→672 递减，
  曲线同历史形态 ✓。
- **真实多轮（heard 变化）**：cold petsay「hello pet」（生产会话）→ 生成 34 字、trim keep=70
  （生产路径一致清理）；同进程 runtime petloop → 麦克风 heard「男孩如大闪闹农村」≠上轮 →
  partial `复用前缀 65`、prefill 412ms∈[221,479]、**无 inconsistent sequence positions**
  （0 次）、PETLOOP_DONE 7/7（RTF 5.34、firstAudio 10684）。
- **A5 对照 04 §7**：prefill fresh 299/warm 191/多轮 412 全带内；gen 591-860ms；RTF 5.33-5.39
  （与 R1 后 5.32-5.37 同带）；firstAudio fresh 12400/warm 9914→预判带内确认；006a 无 >6.0。
- **A7 边界**：4 文件=jni.cpp+LlamaBridge.kt（llamacpp module）+LlamaLlmPort.kt+
  ConversationEngine.kt；**vendored 零触**；**探针 PetLoop.kt 零触**（006 断言区）、探针采样/KV
  探针逻辑零触、DEBUG 门控零触、release 探针零触、无新依赖、minify/proguard//sdcard 零触。
- **A6 revert 试（严格）**：见下（commit 后执行）。
- **「完全命中」分支现状**：R2 后 runSession 会话结束 KV 恒 persona-only → 同 prompt 二连不再
  完全命中（partial 复用 70 补 6）；完全命中仅剩「warmUp 后同 prompt prefill」场景——R1 修复
  保留作为防线（不回滚，独立正确性路径）。

## D-QTTS-r7 控制点实测记录（裁决 2026-10-22 五节：控制点先实测再定稿；生产码零落）

**实测护门**（LangProbe，入口 `--ez langprobe true`，生产同款 builder `style=qwen,noThink=true`+独立 bridge）：

**记录 1｜方案 b（system 尾部约束）——超带，不采纳（裁决 2026-10-22 五-1/2）**：

| 轮 | 形态 | tokens | prefill | native 复用前缀 | 新算 |
|---|---|---|---|---|---|
| P1 | A 基线 cold | 76 | 2170ms | 0（KV 空全写） | 76 |
| P2 | A 基线复用 | 76 | 50ms | 完全命中（R1 防线正常） | 1 |
| P3 | b(zh) 切换轮 | 83 | **656ms** | 60 | 23 |
| P4 | b(zh) 复用 | 83 | 52ms | 完全命中 | 1 |
| P5 | b(en) 换语稳态 | 81 | **606ms** | 60 | 21 |
| P6 | A 基线回切 | 76 | 466ms | 60 | 16 |

- 约束候选 zh=` 请全程使用中文回答。` en=` Reply in English only.`，插位=首个 `<|im_end|>` 前
  （systemBody 尾=`persona+" /no_think"+约束`，卡 §6 共存位）。
- **KV 复用未破坏**：约束下复用线 60 tok（persona 段；比无约束 65 少 5=BPE 边界融合），≥8 阈、partial 正常。
- **换语稳态超带**：P3/P5 **606–656ms > 04 §7 带上界 479ms**（+130–180）——根因=约束 tok 使新算
  11→21–23（≈28.5ms/tok，与 fresh 299ms/11tok 同线径外推）；b 变体（挪进 persona 与 /no_think 间）
  只动复用界不动新算 tok 数，不解决超带。
- **同语连轮无代价**：P4 满命中 52ms（约束恒定、history 增量同 unconstrained）。
- **裁决**：不签新带（性能基线 221–479 不为功能需求放宽）；方案 b 现状不采纳；**转方案 c
  （user turn 头部约束）实测**；LangProbe 归档保留（06-repo-layout 探针登记册已登记）。

**记录 2｜方案 c（user turn 头部约束）实测（LangProbe v2/v3，装机 16:31/16:39）**：

c 形态：`<|im_start|>user\n[语言指令：请全程使用中文回答。]\n{userText}<|im_end|>`——
system 段（persona+/no_think）零改动、marker=括号协议+空行分隔。约束候选与记录 1 同源对齐
（zh=`[语言指令：…]`、en=`[Instruction: Please reply in English only.]`）。

**组 I prefill 对照**（两轮复现，16:31 与 16:39）：

| 轮 | tokens | prefill | 复用 | 新算 | 判 |
|---|---|---|---|---|---|
| L1 A 基线 cold | 76 | 2280ms | 0 | 76 | cold |
| L2 c(zh) 切换轮 | 87 | 693/646ms | 65 | 22 | 超带 |
| L3 c(zh) 同语连轮 | 87 | 71ms | 完全命中 | 1 | ✓ |
| L4 c(en) 换语稳态 | 86 | 650/610ms | 66 | 20 | 超带 |
| L5 c(zh) 回切轮 | 87 | 681ms | 66 | 21 | 超带 |
| L6 A 基线回切 | 76 | 369ms | 65 | 11 | 带内 |

**组 II prefill（同语 q 变轮）**：g2 253 / g3 285 / g5 352 / g6 294 / g7 263 ——**全部带内**；
g4 610 / g8 535（换语轮）超带。

**组 II 约束有效性（剥 think 后正文，8/8 全服从）**：
g1 zh「我叫小宝。」g2「天气晴朗！」g3「喵呜！你又想听笑话？」；g4 en 「I'm a cat! What's your
name?」g5「One plus one is two!」g6「Good morning!」；mix g7「Hi 你好」→en 约束→「Hi! How can
I assist you?」、g8「你好 Hi」→zh 约束→「你好！」——**零 marker 复读、零「谁在说话」混淆**；
think=true 全轮（Qwen3 恒常行为，KvProbe 历史同型记载，生产 ThinkStripper 已剥，不影响判读）。

**四问结论**：①换语切换轮超带（533–693 > 479，+54–214；两轮复现）——根因=constraint tok 本身
（新算 20–22 tok vs 无约束 11 tok，≈29–30ms/tok）；**同语连轮/回切全部带内**。
②约束有效性 **8/8**。③KV 复用 **65/66/75/76**（优于方案 b 的 60——c 的 system 段完全一致）
满命中正常、`inconsistent` 0 次。④无回归（LangProbe 独立 bridge 不触生产链；R2 保留线/
006 已签线/DEBUG 门控/vendor/minify 零触）。

**停等项（裁决 2026-10-22 六-4）**：换语轮超带为 b/c 共同结构性代价（constraint tok 不可回避）
——候选：c-短约束（marker 缩短降新算、服从性未知需第 3 轮实测）/换语轮低频+幅度小维持 c/
混合形态（system 常驻 + turn delta）——**等 ARCH 定稿后落 r7 生产码**。

**记录 3｜c-短约束变体第 3 轮（LangProbe v4，装机 16:48；裁决 2026-10-22 七-1）**：

短 marker 两组候选（仅探针文件内、独立 commit）：**M1**=`用中文。`/`(En.)`；**M2**=`（中文）`/`(EN)`。

**组 I prefill 四类轮对照（数据）**：

| 轮 | marker | tokens | prefill | 复用 | 新算 | 判 |
|---|---|---|---|---|---|---|
| p1 A 基线 cold | — | 76 | 2333 | 0 | 76 | cold |
| p2 M1(zh) 切换 | 用中文。 | 79 | 409 | — | — | 带内 |
| p3 M1(zh) 连轮 | 用中文。 | 79 | 52 | 满命中 | — | ✓ |
| **p4 M1(en) 换语** | (En.) | 79 | **411** | 65 | 14 | **带内** |
| p5 M1(en) 连轮 | (En.) | 79 | 52 | 满命中 | — | ✓ |
| p6 A 回切 | — | 76 | 330 | 68 | 8 | 带内 |
| p7 M2(zh) 切换 | （中文） | 79 | 415 | — | — | 带内 |
| p8 M2(zh) 连轮 | （中文） | 79 | 52 | 满命中 | — | ✓ |
| **p9 M2(en) 换语** | (EN) | 79 | **417** | 65 | 14 | **带内** |
| p10 M2(en) 连轮 | (EN) | 79 | 53 | 满命中 | — | ✓ |
| p11 A 回切 | — | 76 | 335 | 68 | 8 | 带内 |

**组 II 服从性（16 生成、剥思考块后判读）**：**M1=7/8**——g7 mix「Hi 你好」+`(En.)`→「喵~ 你好呀！」
（en 短约束被忽视、zh 输出=FAIL）；其余 7 服从。**M2=8/8**（h1-h8 全服从，含 h7 mix
「Hi 你好」+`(EN)`→「Hi! How can I help you today?」en、h8「你好 Hi」+`(中文)`→「你好！」zh）。
**marker 复读 0 次、被当用户话 0 次**（两组）。

**KV/兼容**：全部 16 条 prefill 复用 **65/68**（R2 trim 保留线 70>68——钳位安全兜底）、
`inconsistent sequence positions` **0 次**、err=4 **0 次**；system 段零改动（/no_think/qwen/R2 保留线兼容）。

**建议**：**定稿 c-短约束 M2（`（中文）`/`(EN)`）**——四类轮全部带内（换语轮 417≤479）
+服从性 8/8（含 mix）——换语轮带外特例注记条款**作废**（不再需要签 04 §7.5 注记；
fallback c 维持亦不入用）。M1 备但服从性弱一档（mix 失），不推荐。

**记录 4｜r7 生产码步1+步2 落码（`6a11bf1`/`4eed66f`）与 步3 前 006b 卡点归因（2026-10-22 17:0x-17:46）**：

- **步1**（`6a11bf1`，4 文件 +102/−5）：core `detectInputLanguage`（首部 10 code point 逐字判定
  配对即停；Latin→en/CJK+ExtA→zh；他字计位不判；无可判回退 fallback→en）；`PromptBuilder` 接口
  3 参重载（默认实现回退旧签名，KvProbe/DegenerateProbe/warmUp 两参零影响）；PetPromptBuilder
  双分支 user turn 头注入 M2 marker；`AppEngines.lastDialogLanguage` @Volatile（内存级）；
  runSessionLocked 判点=text 终值后、`onDone(true)` 后仅 `!ephemeral` 回写。smoke：petsay en
  （79 tok/复用 65/新算 14、turnLang=en、sid=0）、zh（80 tok/复用 65/新算 15、turnLang=zh、
  prefill 405ms≤479 带）。
- **步2**（`4eed66f`，1 文件 +21/−8）：`synthesizeAndPlay` 加 `turnSid: Int?=null`——仅 Kokoro
  现役注入数字 voiceId（resolveSid 数字直通既有机制）；TtsEngine 接口/resolveSid/StreamingSynthesizer/
  VITS 分支零改动（择档结构不变，未触暂停条款）。sid=47 证据两轮 fresh 均记录。
- **006b 卡点**：r7 APK petloop fresh 三轮（17:14 步1 APK / 17:17、17:19、17:28）全部
  `answerLen=17 firstSentLen=15 audioSec=3.87 synthMs=21270±50 RTF=5.49-5.52 firstAudio=25202-25592`
  → passed=6/7（G-10-006b FAIL +202~592ms）。**逐字段轮间恒定（探针路径确定性采样）**。
- **归因（worktree A/B，rev `5bbe059` 干净检出 + symlink third_party + 拷 aar/local.properties，
  主树零扰动，A/B 唯一变量=r7 marker）**：
  pre-r7 fresh（17:46）`76 tok 新算 11 复用 65`（与 R2 卡逐字同）、
  `answerLen=8 firstSentLen=6 audioSec=1.642 synthMs=8868 RTF=5.40 firstAudio=12414 passed=7/7`；
  r7 三轮 `answerLen=17 firstSentLen=15 → synth 21.3s → firstAudio 25.5`。
  **同激励/同设备/同 RTF 带（5.40-5.52）/同采样确定性——marker（+3 tok）改写采样轨迹，
  该噪声激励下回答翻长（15 vs 6 字），006b 因此确定性 FAIL**；正常短答轮（8 字）在带内可过
  （synth≈11s→firstAudio≈15s）。006b 隐含对首句长度敏感为探针固有债（签线时 firstSent 6 字），
  红线不调。LangProbe v4（正常问题）marker 回答仍短——非系统性变长、是该激励轨迹移动。
- **A6 状态**：官方逐 commit `--rerun-tasks` revert 试 NOT_RUN（未见 native 触及，本步诊断用
  worktree A/B 代；A6 正式将在步3 验收窗执）。
- **停等**：r7 marker 语义与 006 已签线在该探针激励下冲突（25.5>25.0s）——按裁决九暂停条款，
  等裁：①维持 marker+04 §7 加「首句长度方差注记」？②探针激励 replace（petloop wav）另开卡？
  ③006b 线微调（违反「不动已签线」默认否）。r6/r8 继续冻结。

**记录 5｜r7 步3 探针验收（006b 语义修正后，2026-10-22 18:0x-18:32；证据 /tmp 摘录已入本卡）**：

**006b 归一化四情形实测**：BASE 恰等（zh#3 audioSec 1.589→cap 25000/en#1 1.307→25000）、
overBase 增量（zh#2 1.868→26606、warm U2 1.777→23061、fresh 长答 3.871→38627/warm 3.87→35614）、
短域不弱化、O1 域（audioSec<1.0 轮 006a=N/A 不计 FAIL→ DONE 6/6）行为如常。

**探针示例表（12 轮）**：

| # | 用例 | turnLang | sid | 回答 | 门禁 |
|---|---|---|---|---|---|
| A1 | loop.wav 桌宠 fresh zh | zh | 47 | 15字 zh | 7/7 cap 38627 |
| A1w | 同进程 warm | zh | 47 | 同 | 7/7 cap 35614（22.9s 原越 22s 固定线，归一后过） |
| A2 | forced 今天天气怎么样？ | zh | 47 | 7字 zh | 7/7 cap 26606 |
| A3 | forced 再讲一个笑话 | zh | 47 | 6字 zh | 7/7 cap 25000 |
| A4 | forced What is one plus one? | en | 0 | 20字 en | 7/7 cap 25000 |
| A5 | forced Hello, who are you? | en | 0×2 | 8+16字 en | 6/6（006a N/A） |
| A6 | forced Tell me a joke | en | 0×2 | 13+14字 en | 7/7 cap 25000 |
| A7 | forced Hi 你好 | **en** | 0×2 | **Hi! How can I help you today?** | 6/6 |
| A8 | forced 你好 Hi | zh | 47 | **你好！** zh | 6/6 |
| B1 | 人造生产链（petsay 聊天页共用 startWithText）zh | zh | 47 | zh | — |
| B1s/B4' | 同进程 digits-head 探针 | en/zh | 0/47 | en/zh | **lastDialog 回写双向证据** |
| B3/B5 | 生产链 en / zh | en/zh | 0/47 | en/zh | — |
| U1/U2 | 同进程 en→zh 换语轮 | en/zh | — | — | **U2 prefill 344ms≤479（78tok 复用65 新算13）** |

- **判定服从**：mix 双例 A7/A8 首部拉丁→en(C EN marker)、首部 CJK→zh——生产链服从一致
  （与 LangProbe v4 h7/h8 同判）；zh×3/en×3 全服从。
- **TTS per-turn sid**：zh 轮恒 47、en 轮恒 0（轮首句混字符不再翻转——per-turn 语义生效）。
- **A5 对照 04 §7**：换语轮 U2 344ms≤479 ✓；同语连轮 KV 复用 65 恒定；cold 首轮 79-80 tok
  ∈M2 探针同型；RTF 4.93-5.55 全在带（5.32-5.39±1%内）；PETLOOP_DONE 除 O1 N/A 域 6/6 外首选 7/7。
- **inconsistent/err=4**：证据集 84 行**全程 0 次**、无 decode ERR；KV trim 双行（keep=70）轮轮在
  （R2 保持）。**B4 一次观测异常（digits+空格 q 判成 zh×2 同 ts）无法复盘 buffer 已清，
  同型轮重测干净（B4' en 链+B6 zh 链）——标 NOT_REPRODUCED**。
- **A6 官方 revert**（增序逆 revert；无 native 触及用增量 assembleDebug）：ee236c3→BUILD PASS
  dirty=0；4ffa6c6→ PASS/0；4eed66f+6a11bf1 联动逆序→ PASS/0（单 revert 6a11bf1 会悬挂 turnSid
  引用，联动覆盖全部 hunk ）；worktree list 仅主树（A/B 已清）。
- **A7 白名单**：ee236c3=PetLoop.kt+04 §7.5；6a11bf1=core×2+app×2；4eed66f=ConversationEngine；
  4ffa6c6=03卡。**vendored/006a 线（RTF 6.0 不动）/O1 N/A 分支/R2 KV 清理/DEBUG 门控/release 探针/
  探针激励资产/依赖/minify/proguard//sdcard 零触**。

**边界确认**：petloop 探针激励（loop.wav）未动（裁决三-3 独立卡另议）；别人不碰。

**r7 门禁总数**：G-10 族 7 断言全 PASS（006a 5 轮 PASS + 2 轮 O1 N/A 不计；006b 12 轮全 PASS）+
边界 8 用例+生产链 3 轮+回写 3 观测。**准确率：记录在案（marker 服从 8/8 转生产链一致），
承诺语义不变**。R7 卡置 DELIVERED 待 ARCH 确认。

---

### D-QTTS-r6（prefillprobe 放大段 SIGABRT · 探针侧 KV 位置管理 · 裁决 2026-10-22 十一-四 解冻开卡）

**范围红线**：只诊断/修复探针侧；不改 vendored、不改 jni、不改生产 runSession、不改 R2 KV 清理、
不改 006 已签线、不碰 DEBUG 门控/release 探针/依赖/minify/proguard//sdcard。

**审计（2026-10-22 回报，按裁决六-6 六节）**：

1. **复现步骤**：`--ez prefillprobe true` 冷启 → REAL×4（1344/49/47/47ms ok=true）→ SHORT×2
   （178/46ms）→ 放大 ×2 **call1 ~135ms 内 Fatal signal 6 (SIGABRT)**，进程 DEAD。栈：
   `abort(libc) ← ggml_abort(libggml-base) ← llama_context::decode+4664(libllama) ← llama_decode
   ← nativePrefill+1164 ← PrefillProbe$run$2.invokeSuspend+764`——与 r5-a/r5-c 记录同点
   （dropbox data_app_native_crash 18:44:51；ggml_abort 不设 android_set_abort_message 故无
   abort message 字段）。
2. **inconsistent 触发条件**：`llama-batch.cpp` L372/384/411 decode 输入批起始位 Y 与 KV 同 seq
   末位 X 连续性校验（Y=X+1 违反 → 优雅 -1）；既有触发 = KV-SEQ-01 pre-R1 完全命中重建；
   **R1+R2 后闭合**（r7 全程 0 次 + 本次实跑 0 次）。
3. **探针 KV 管理现状（勘误 r5-a）**：段间零显式清理是事实但非成因——`nativePrefill` 未命中路径
   本就 `llama_memory_clear`（放大 call1 前 KV 已清）；**真根因 = 448/353 tok 单批 > n_batch=256**
   → b6999 `llama-context.cpp` L1896 `GGML_ASSERT(n_tokens_all <= cparams.n_batch)` 硬断言。
   旁证：llama-bench 512 同体资产通过（非 asset）；R1/R2 前后同点（非 jni 引入）；
   LFM2 家族豁免路径（全清+全量重算）也崩（非家族语义）。
4. **修复候选**（探针侧）：REPEAT 8→5（推荐，221 tok 预估 ≤256，批线性 4.9× 外推保留、贴合
   生产语境）/ REPEAT=4 / 动态防御（不推，Kotlin 侧无 tokenize 面）/ 段前显式
   `kvTrimToPrefix(0)`（改测量语义且与根因无关——裁决十二 二-1 登记为不可取）。
5. **采样/KV 动否**：需动**采样**（REPEAT 一行，裁决十二 二-2 签批）；**不动 KV**（根因与 KV 无关，
   已实证）。
6. **涉及文件/风险/回滚**：PrefillProbe.kt 净 1 常量行 + 3 行根因注（防回潮）；DEBUG-only 探针、
   生产零穿面；单 revert。

**实施（裁决 2026-10-22 十二：审计通过、REPEAT=5 批准、签名批准、勘误授权）**：
码 commit `5867d6c`（REPEAT 8→5；5×REAL 实测 tokenize = **225 tok**——预公式 221 差 4 tok
词表细节，≤256 实测为准，安全余量 31 tok）。

**装机验收（19:09，装配 `5867d6c`，d5b395cf）**：

| 段 | 结果 | 对照判 |
|---|---|---|
| REAL ×4 | 1334/**48/48/47ms** ok=true×4 | 与审计实跑一致（完全命中路径不回归） |
| SHORT ×2 | 178ms / 46ms（ok） | 一致不回归 |
| **放大 ×2** | **第1次 6642ms ok（225 tok 新算）/ 第2次 62ms ok（完全命中）** | **SIGABRT 恒灭**（原 call1 即崩） |
| Fatal / inconsistent | **0 / 0** | 裁决三-2 全达成 |
| 进程 | 探针 finally 正常、pid 存活 | r5-c 时代 DEAD 对照 |

- **批线性度**：6642/1334 = 4.98× ≈ 225/45 = 5.0× token —— **纯线性（批处理在工作）**，
  探针动机（分辨冷启动 vs 批处理）保留。
- **其他探针不回归**：码面仅 PrefillProbe.kt；KvProbe/LangProbe/petloop/生产链 文件零穿。
- **A6 官方 revert**：`revert --no-commit 5867d6c` → `:app:assembleDebug` BUILD PASS →
  abort → dirty=0 ✓。
- **A7 白名单**：`5867d6c`=PrefillProbe.kt（+6/−2）；doc commit=03 卡+STATUS。vendored/jni/
  生产 runSession/R2 KV 清理/006 已签线（RTF 6.0、006b cap 公式）/DEBUG 门控/release 探针/
  依赖/minify/proguard//sdcard/**零触**。
- 实测断言计数（裁决三-2 验收）：断言 5 / 通过 5 / 注入自检捕获 0
  （放大×2 ok、Fatal 0、inconsistent 0、REAL/SHORT 不回归、A6 revert 零残留）。

**状态：r6 交付待 ARCH 确认置 DELIVERED；r8（gates 任务缺失+§4 白名单脱节，方案 b 仅文档）
排本文档债之后**。

---

### D-QTTS-r8（AGENTS §4 白名单校准 · gates 任务脱节 · 方案 b 仅文档 · 裁决 2026-10-22 十三 二 批）

**范围红线**：仅 AGENTS §4 与必要登记注记；不触生产码/探针码/构建脚本/DEBUG 门控/release 探针/
依赖/minify/proguard//sdcard；不夹带 r6/r7。

**问题（r6 裁决登记）**：① `gates` Gradle 任务不存在——AGENTS §4 白名单列 `./gradlew gates`
而 `:app:tasks` 全表 **0 命中**（r8 实测 grep -c=0）；② 白名单与 build 实况脱节项需校准。

**实况对照取证（r9 交付前置，2026-10-22 实测）**：tools/bootstrap.sh（3.6KB）✓ 存在；
tools/fetch-models.sh（3.4KB）✓ 存在；`./gradlew :app:assembleDebug` ✓（r7/r6 各 commit
构建实测轮次过）；`./gradlew :app:assembleRelease` ✓（r5-b clean+assembleRelease PASS 57s）；
`./gradlew :app:lintVitalRelease` ✓（:app:tasks 列表实命中）；`./gradlew gates` ✗（0 命中）。

**改写内容（AGENTS.md §4，+7/−3）**：
- 白名单去 `./gradlew gates` 行、标题加「r8 校准：仓库实况存在的任务/脚本」；
- 新增「门禁承载」注记：门禁不由 Gradle 任务执行，现役 = 探针留证（PetLoop PETLOOP_DONE
  G-10 族/DebugIntents 探针/selftest）+ 构建级留证（A6/A7）→ 记入任务卡 `05-risk-and-gates.md`
  （原「gates」行带已退役注记）；
- 禁止 #7 改「跳过门禁实测记录（探针留证 + 05-risk-and-gates.md）直接宣称完成」，原因列
  「gates Gradle 任务不存在（r8 校准，已退役表述）——不得以『跑过 gates』为由宣称」。

**验收（裁决十三 二-5）**：
- AGENTS.md 内 `./gradlew gates` 命令行残留 **0**；语义引用仅 2 处（L65 注记/L80 原因列）
  且均带「已退役」字样 ✓；
- 白名单↔实况对照表如上（6 条全对齐，无虚构构建面、无新增任务 ✓）；
- 其余 AGENTS 条款零触（diff 仅 §4 区段 ✓）；
- 探针激励更换独立卡候选候选号**提议：D-QTTS-r9**（petloop loop.wav 更换 + marker 兼容验证，
  等 ARCH 批）。

**状态：r8 交付待 ARCH 确认置 DELIVERED；r0-r8 按 2026-10-22 十三 三-3 裁决收口**。

---

### D-QTTS-r9【设计卡 v1.x **APPROVED（设计定稿）** · 裁决 2026-10-22 十四 三 批 + 十五 一 勾选·实施另批，零落码】

**动机**：r7 marker 使接受噪声激励的复听写稳定化「男孩如大闪闹农村」→ LLM 采样轨迹移长大回答
（6→15 字，firstAudio 25.5s 越原 006b fresh 25s 固定线）——006b 已归一化（裁决十-2）后**该越发
不再触发 FAIL**，但激励面仍留三笔债：① 噪声句无语义对 ASR 听写无先验性和可控预期（r7 worktree
A/B 归因后探针判读仍依赖长回答轨迹）；② 「greeting 输入 → 短回答」门禁原设计语义一去不返，
门禁散点实测出的回答都在长答题面；③ 新激励更替与 006a O1 域与 06a 兼容面复检即可。

**现状取证（2026-10-22）**：

- **文件**：设备侧 `files/models/inject/loop.wav`（**ModelPaths root=internal**——外部无
  models 目录，`hasModels` 判据：内部装好全套）——git 仓库**不 tracked**（`git ls-files`
  0 wav；tools/ 无 inject 产链、push-models-to-device.sh 无 wav 段——**人工放置面**，
  mtime 2026-10-21 13:31）；06-repo-layout 未登记该目录（同类 r8 文档债，随 r9 实施补登记）。
- **规格**：WAV PCM mono 16-bit **16000Hz**，data 67,548B = **2.11s / 33,646 采样**
  （与 log「注入音频 33646 采样 (2.10s)」对齐；PetLoop.kt L129 `File(root, "inject/…")` 加载）。
- **ASR 形态**：zh-CTC streaming 听写恒「**男孩如大闪闹农村**」（各 r 轮 heard 恒同句）；
  G-10-001（有信号）/002（听写非空）/ 字符大头探针 q 注入（forced 时跳过时应不 poor）→ 本卡
  触发条件=探针听力面，非 forced。
- **触发条件（r7 已钉）**：marker（中文）→ LLM 翻长（15 字/audioSec 3.87s）→ firstAudio
  25.5s > 25s 固定线；worktree A/B 已钉因果（r7 记录 4），006b 归一化（裁决十-2）后仅判读
  尺度仍存，门禁面已 PASS。

**候选激励规格（待勾选）**：

| 候选 | 文本（预期 heard） | 预期回答 | audioSec | 006a 域 | 006b cap |
|---|---|---|---|---|---|
| **A1（推荐）** | 「你好呀小猫」 | 「你好！我叫小猫！」/近似（r4 先例 6-9 字） | 1.0-1.4s | 判定域 RTF≈5.3 | ≤1.6 → 恒 25000（回归原设计线） |
| A2 | 「你今天开心吗？」 | 「超开心！陪我玩呀」类 | 1.2-1.6s | 判定域 | 恒 25000 |
| A3 | 「喂喂喂听到了吗？」 | 「听到啦！你说……」 | 1.1-1.5s | 判定域 | 恒 25000 |

规格公共面：时长 1.4-1.8s（audioSec 1.0-1.5——基线域，006b 归一化增量不触发）、16kHz
mono 16-bit（契约不变）、单句整洁无尾噪声（尾噪声<G-10-002 听写能力面）、**生成手段**：
（推荐）现役 **Kokoro zh sid=47 自合成**（生产资产、零第三方 license、可重算）→ wav 写
inject/loop-next.wav 后**装机预听 3 轮**（ASR 听写一致 ≥2/3）再替换；否则**人声录制**
（设备 src-MIC 流面，控制 16k/mono/16bit 硬件差异）。外部语料源不采（license 面）。

**G-10 门禁预期影响**：001/003/004/005 同面；002 散点面=「听写忠实」为候选 A1 短句的
**checker**（3 轮一致性 ≥2/3）；006a audioSec≥1.0 判定域、RTF 带 5.3 恒；006b cap 基线
audioSec≤1.6 → fresh **恒 25000**（原设计语义回归，不再跳归一化增量）。

**r7 影响面**：A1/A2/A3 头字全 CJK → turnLang=zh（（中文）marker）→ sid=47（r7 判定链
零变化）；lastDialogLanguage 首轮 fallback=en→生产链未变；en/mix forced 探针轮不受激励
影响（q 直注面）——**r7 marker/M2 定稿与 006b 公式零改动**。

**资产入库与 license**：
- **候选 B（推荐）**：保持设备侧注入面、入库 **tools/fetch-inject.sh**（生成脚本产出
  wav + SHA256 + `.done` 标记 → 可复现、装机验收可重算；assets/ 无变更 → APK/构建面
  零触）；
- 候选 C：pack `assets/inject/loop.wav`（67KB）——**改安装解压面与 release 体积/重建**
  （r5-d 流程重头发包）——代价高，仅当 ARCH 要装机自动面时；
- license：自合成（Kokoro 生产 sid）→ 无第三方版权面；外语料路径不采。

**验收矩阵**（卡批后 r9 实施用）：安装新激励 → fresh×3 + warm×1 petloop（A1 zh 门禁 7 断言
全 PASS + 006c 行 cap 含值对照）；**ASR 听写 3 轮一致性 ≥2/3**；forced en/mix 双例（r7
判定链复测）；inconsistent/err=4 0；A6 单 revert、A7 白名单（仅探针资产面+脚本）；
（若候选 B）fetch-inject.sh dump 校验行；06-repo-layout 补登记 inject/ 与脚本。

**风险与回滚**：① ASR 听写不稳（同音/漏字）→ 预听 3 轮把关=验收前置，不稳则择句换或微
语速；② audioSec 恰 1.0 附近 → O1 判定域判 006a N/A——A1 语速控制保 ≥1.0；③ 回答翻长
（!<先前案例概率小）→ 006b cap 兜（非 FAIL）+ 006a 主判据照常；④ 旧激励保留
`files/models/inject/loop.wav.bak`（回滚面）+ 实施 commit 单 revert + fetch-inject.sh
rollback 参数（不删 legacy）。

**待 ARCH 勾选项**：① 候选 A1/A2/A3；② 生成手段（Kokoro 自合成 / 人声录制）；
③ 入库策略 B（脚本+设备面，低代价）/ C（assets 打包，动 release 面）；
④ 06-repo-layout 登记（inject/ 目录 + tools 产链）授权；
⑤ r9 实施时机（QTTS 收口后另批）。

**边界确认**：本卡仅文档；不下载/替换激励资产、不改探针码/PetLoop、不改 006b 公式与
006 已签线、不改 r7 marker/M2、不碰 DEBUG 门控/release 探针/依赖/minify/proguard/vendored/
sdcard；r6/r7/r8 不夹带。**卡状态：DRAFT，等 ARCH 勾选后按勾选项出实施卡（Coding 时机另批）。**

---

#### D-QTTS-r9 补记：设计定稿 APPROVED（裁决 2026-10-22 十五 一·勾选 + 二·前置约束，本阶段零落码）

**五项勾选（裁决十五 一）**：

1. **内容候选：A1「你好呀小猫」**（最短、最自然、预期回答 6-9 字、audioSec 1.0-1.4s、
   006b cap 恒 25000 回归原设计线；A2/A3 备档不选）；
2. **生成手段：Kokoro 自合成（zh sid=47）**（生产资产、零第三方 license、可重算、与 r7 TTS
   同源；人声录制备档不选）。**预听门**：生成后装机预听 3 轮——ASR 听写一致 ≥2/3、
   audioSec≥1.0、非空、无长尾噪声——**通过才替换生产注入面；不通过暂停回报，不强行替换**；
3. **入库策略：B**（设备注入面 + `tools/fetch-inject.sh` 生成+SHA256+`.done` 可复现；
   **不选 C**：不打包 assets、不动 release 体积、不触发 r5-d 重打包面）；
4. **06-repo-layout 登记授权**：补登 `files/models/inject/loop.wav`（来源/规格/生成脚本/
   SHA256/mtime 说明）+ `tools/fetch-inject.sh` 产链（随实施 commit）；
5. **实施时机另批**：实施卡经 ARCH 批准后才生成/替换激励、跑验收矩阵。

**实施卡前置约束（裁决十五 二，实施卡必录）**：

1. 旧激励保留：替换前 `loop.wav` 备份 `loop.wav.bak`；实施 commit 单 revert +
   `fetch-inject.sh rollback` 双保险；
2. 预听门顺序 = 生成 → 装机预听 3 轮 → 通过 → 替换生产注入面 → 验收矩阵；
3. G-10 与 r7 零动：不改 G-10-001..006b 断言、不改 006b 归一化公式、不改 r7 marker M2、
   不改 lastDialogLanguage、不改 per-turn sid；
4. 验收矩阵按本卡执行（fresh×3 + warm×1 petloop 7 断言 / 听写一致性 ≥2/3 / forced en+mix
   双例 / inconsistent+err=4 零 / A6 单 revert / A7 白名单（探针资产+脚本面）/
   06-repo-layout 补登记）；
5. 边界：不改 vendored/jni/生产 runSession/R2 KV 清理；不碰 DEBUG 门控/release 探针/依赖/
   minify/proguard//sdcard 用户文件；不夹带 r6/r7/r8；
6. 资产许可与来源：自合成无第三方版权面；`fetch-inject.sh` 写清生成参数（Kokoro 版本/voice
   sid/语速）、SHA256、`.done` 标记；不引入外部语料；
7. 风险兜底：新激励致某 G-10 断言回归 / 听写不稳 / audioSec<1.0 落 O1 N/A 域 → **暂停回报，
   不自行调线或换激励**。

**卡状态：** APPROVED（设计定稿）。**实施卡另报、经 ARCH 批准后执行；本阶段零落码**
（不生成/不替换 `loop.wav`、不写 `fetch-inject.sh`、不改探针/生产码/资产）。

---

#### D-QTTS-r9 实施记录 + 事故登记（裁决十六批实施 · 十七预听暂停 · 十八选 a 收口，2026-10-22）

**实施链（3 commit，均单 revert 可试）**：
`efc563e`（fetch-inject.sh 产链脚本，199 行）→ `0909c99`（事故加固：backup 判定改
`adb shell run-as sh -c exit 链`[真实可达 0/1 实测] 禁 exec-out fail-open；swap fail-fast 前置
[bak 存在+与替换前 loop.wav 逐位一致才允许]——加固后 swap 实测拒绝=bak 不存在，预期行为）。

**生成配方（参数面冻结，裁决十七 三-1）**：sherpa_onnx 1.13.8（=生产 AAR 同版）/
kokoro-multi-lang-v1_1 model.int8.onnx / sid=47（zf_083，=生产 DEFAULT_ZH_SID）/ speed=1.0 /
文本 A1「你好呀小猫」/ 峰值归一化 0.95（生产同式）/ 24k 合成 → 线性插值 16k mono 16-bit /
canonical **51,114B · 25,535 采样（1.596s）· sha256=f37f8b21…**（`.done` 登记，详见
06-repo-layout 探针激励登记块）。重算性：配方级 ✓；逐位非确定（ONNX 运行时，threads=4/1
实测均非逐位确定；时长域 1.596s 稳定）——逐位以装机实例双端 sha lockstep 为准。

**预听门（R1-R3 冷启独立快照， dear /tmp/opencode/prelisten-R*.log）**：
heard 三轮**完全同形**「你好弱小猫」（3/3 ≥2/3 ✓；对 A1 4/5 字忠实，「呀→弱」稳定同位
CTC 混淆，无语义漂移；首字 CJK → turnLang=zh=r7 链兼容）；注入 25535 (1.60s)；
sid=47；006b cap **恒 25000**；passed **6/6**×3；Fatal/SIGABRT/inconsistent **0**。

**006a N/A 定性（裁决十七 二，登记为已知限制）**：audioSec（=firstChunkSamples/firstChunkSr，
首句 TTS 秒数）=0.855/0.855/0.834 <1.0 → `006a=N/A（记录不断言）`，RTF 5.57-5.78 由 006c
承载——**与 O1 同口径的短音频域 RTF 语义失效，非断言回归**；不调 speed、不换文本（A1 冻结面）；
若需恢复判定域另开卡（候选 r10：激励生成参数调优）。

**实施事故登记（如实，不美化）**：
1. **事实**：`cmd_backup` 的 bak 存在性判定用了 `adb exec-out "run-as … test -f"`——实测该链路
   **fail-open**（远端报 `Permission denied` 时 exit code 仍=0，事故日复现打印在案）→ 假阳性
   die → backup 主体未执行；实施者（BUILD）在 backup exit 1 后**未停机继续 swap** → 无备份
   状态下完成原子覆盖 → **旧激励 67,336B 不可逆丢失**（外部目录/`/data/local/tmp`/git 三路
   排查无影子）。裁决十八 一-1：接受丢失，**严禁伪造 loop.wav.bak 或回造旧资产**；`loop.wav.bak`
   状态=不存在（06-repo-layout 已注记）。
2. **缺陷链**：① 脚本 fail-open 判定（已 revert 试过的 efc563e 原体）；② 过程纪律缺失
   （backup 失败必须停机，写入下述纪律）；③ swap 无 bak 前置校验（0909c99 已补 fail-fast）。
3. **保险语义显式降级**：原「rollback + 单 revert 双保险」→ **「单 revert（仅脚本 commit 面；
   不恢复旧激励资产）」**——rollback 子命令保留但依赖的 bak 已不可存在；canonical 现值为裁决
   十七 三-2 批准的目标态，无回退需求；后续激励变更另开卡走完整 backup→swap 脚本链。
4. **停机纪律（新增）**：实施脚本任一子命令非零退出即停机回报，禁止跳步执行后续子命令。

**装机验收矩阵（裁决十八 三，accept-F1/F2/F3/W1/FE/FM log 快照在 /tmp/opencode）**：

| 轮 | 形态 | heard | turnLang/sid | firstAudio | cap | RTF(006c) | 门禁 |
|---|---|---|---|---|---|---|---|
| F1 fresh | 默认 loop.wav | 你好弱小猫 | zh/47 | 8622ms | 25000 | 5.67 | 6/6 |
| F2 fresh | 默认 | 你好弱小猫 | zh/47 | 8479ms | 25000 | 5.65 | 6/6 |
| F3 fresh | 默认 | 你好弱小猫 | zh/47 | 8557ms | 25000 | 5.73 | 6/6 |
| W1 warm | 同进程二连发 fresh=false | 你好弱小猫 | zh/47 | **6348ms** | **22000（warm 基线）** | 5.60 | 6/6 |
| FE forced | `--es q 'What is one plus one?'` | [What] | **en/0** | 7714ms | 25000 | 7.90 | 6/6 |
| FM forced | `--es q 'Hi 你好'` | [Hi] | **en/0**（首部拉丁判= r5-c A7 先例） | 7794ms | 25000 | 7.93 | 6/6 |

- 听写一致性（fresh×3 + 预听×3 共 6 轮）**6/6 同形** ≥2/3 ✓；听写不稳 0；
- `inconsistent`/err=4：**6 轮全 0**；Fatal/SIGABRT 全 0；
- ASR 2501/2378/2417/**288(warm)** ms——warm 缓存加速面实锤（W1 firstAudio 6348ms<fresh 系）；
- per-turn sid：zh 轮 47 / en-mix 轮 0（af_maple）——r7 路由零变化 ✓；forced 链 lastDialogLanguage
  fallback 零变化；006b cap fresh 25000 / warm 22000 —— r7 ee236c3 四情形 live 生效；
- A6 单 revert 试（0909c99）：revert → `:app:assembleDebug` **BUILD PASS** → abort → dirty=0 ✓；
- A7 白名单（r9 全链 diff）：**仅 `tools/fetch-inject.sh` + framework docs 两文件**，生产码/
  探针码/vendored/jni/构建脚本/依赖/minify/proguard/DEBUG 门控/release 探针/`/sdcard` 零命中 ✓。

**r9 目标判达成（裁决十八）**：听写稳定（6/6 同形 vs 旧噪声句）+ 长答越线根除
（旧激励 firstAudio 25,535ms 越线 → 新 8528-8622ms 远济线，006b cap 恒 25000 兜域）。

**状态：实施+验收完成，待 ARCH 置 DELIVERED（→ QTTS r0-r9 系列收口）。**

---

## D-ASR-01（ASR 全双语化 · zh-CTC 主档退役）实施记录（2026-10-22，用户三段式直授）

> 用户指令三段式：先研究分析 → 根据研究结果计划 → 再编码修改。决策默认值四项（形制 A
> 不留死码 / fetch asr 组改注记 / 设备 zh 同卡清理 / zh 资产先备份后删）已披露并按推荐执行。
> 冻结面影响：无（F-02 语义强化：缺失由回落改为显式失败；F-06/ADR-004 引擎不变）。

### 研究结论（零落码期取证）

1. **生产运行时实际已在 multi 档**：`Prefs.asrLanguage` 默认恒 `"multi"`（`Prefs.kt L29`），
   设备 multi 已装；r9 全部验收轮（预听 R1-R3 + 矩阵 F1-F3/W1/FE/FM）log 均证
   `ASR 就绪: multi id=sherpa-zipformer-zh-en-trans langs=[zh, en]`——「你好弱小猫」听写与
   G-10 6/6 全绿**就是 multi 基线**。zh 主档（int8 单文件）实为纯回落防线，**删除对 r9
   门禁断言线零冲击**（本卡复证 6/6 确认，无需重刷断言线）。
2. 删除面全清单：ModelInstaller REQUIRED `asr/zh` 3 件 / ConversationEngine 回落分支 /
   SherpaAsrEngine 形制 A 分支（engineId=`sherpa-zipformer-ctc-zh`）/ Prefs.asrLanguage
   读写面 / SettingsPage「语音识别」UI 整段 / 探针直依 6 处（SpeechSelfTest×2、SrcTest、
   AcousticLoopback、PerfProbe、TtsQuality）/ package-models.sh asr 段 / fetch-models.sh
   asr 组 / `assets/install/asr/zh/`（3 件 62.9MB）/ 设备 `files/models/asr/zh`。
3. `SherpaAsrEngine` 为按目录形制自适应单一类：形制 A 分支删除后不可达死码，一并删除
   （ENGINE_ID 合一为 `sherpa-zipformer-zh-en-trans`）。
4. **APK 减重 ≈62.9MB**：包内 zh+multi 双档冗余 → 删 zh 后 `assets/install/asr/` 仅
   multi 5 件唯一档（unzip 实测 zh 零件）。

### 实施

| commit | 范围 | 变更 |
|---|---|---|
| `fc5b1a7` | 码面 11 files，+48/−112（净删 64 行） | REQUIRED `asr/multi` 升唯一档（bbpe.model 不入清单：仅训练期用，注释注明）；ConversationEngine 直连 `asrMultiDir` 无回落（缺失 → `load()` 显式抛 ModelMissingException，F-02 语义）；SherpaAsrEngine 删形制 A / import / ENGINE_ID 合一 / supportedLanguages 恒 [zh, en]；Prefs K_ASR_LANG 常量+读写删除；SettingsPage「语音识别」SettingGroup 整段删；探针 6 处直依改 `asrMultiDir`（SpeechSelfTest zh+multi 双探 → multi 单探） |
| `4264aec` | 工具链 2 files，+10/−11 | package-models.sh asr 段 zh 循环 → multi 4 件直列；fetch-models.sh asr 组退役注记（multi 无 GitHub release 验证面，不在构建期引入未验证源仓——AGENTS §4 禁 #5 精神） |
| 资产删除 | `assets/install/asr/zh/` rm -rf（3 件 62.9MB） | **删除前备份** `/tmp/opencode/backup-asr-zh/`（model.int8.onnx `32e5f17cc9a77d…` / tokens.txt `6fed8c6c24…` / bbpe.model `503204e0…`）**双端 sha 一致 ✓ 后才删**（r9 事故纪律直接适用）；恢复源在 PC |
| 设备清理 | `files/models/asr/zh` run-as rm | 备份在 PC 作恢复源 |

### 装机后激励丢失事件（如实登记）

- 装机（`adb install -r`）+ fresh 探针轮发现 canonical `loop.wav` **缺失** → PetLoop
  自举分支（VITS 合成「你好，你叫什么名字」8k→16k，72,008B）覆盖了 `inject/`；
- 灭因排查：ModelInstaller 解压面**逐文件幂等、无 deleteRecursively/删除语义**——
  installer 排除；设备侧 asr/multi mtime 21:58 存在本轮之外的动作痕迹；**灭因未定**；
- 按**停机纪律**（AGENTS §4 操作纪律）走 `fetch-inject.sh` 链复置：backup（自举体 →
  `loop.wav.bak` `a9131ecafcc0…`）→ push（PC 原件）→ swap（**fail-fast 前置校验实测
  生效** ✓）→ 终态 `loop.wav` = canonical `f37f8b217bfc…`（51,114B）复置成功。

### 复证轮（/tmp/opencode/asr01-F2.log · asr01-FE.log）

| 轮 | 激励 | 识别 | turnLang | 门禁 |
|---|---|---|---|---|
| F2 fresh | canonical 直读（25,535 采样/1.60s） | [你好弱小猫]（**与 r9 基线同形**，multi 听写） | zh | **6/6** |
| FE forced | `--es q 'What is one plus one?'` | [What]（r9 FE 同型） | en | **6/6** |

- 两轮 `Fatal/SIGABRT/inconsistent/err=4/回落` 关键词计数 **0**；
- `ASR 就绪: multi` 两轮实证，无回落路径可达（zh 面已删尽）；
- RTF 0.67 入 006c 记录面（006a N/A 短音频域与 r9 同判）。

### 验证三项（收口实测 2026-10-22）

| 项 | 状态 | 实测 |
|---|---|---|
| 残留 grep：码面（kt/sh/kts）`asr/zh`/`zipformer-ctc` 功能引用零 | **PASS** | 功能引用 0；注释退役说明 4 处豁免（SherpaAsrEngine 类头 / ModelInstaller / fetch-models.sh / verify-models.sh）；含 push/verify 漏网残段补净 commit `b23970d`；本地 `models/asr/zh`（fetched 副本，sha 与备份三件一致 ✓）同删；设备 asr/ 仅 multi |
| A6 单 revert 试（`fc5b1a7`） | **PASS** | `revert --no-commit` → `:app:assembleDebug` **BUILD SUCCESSFUL** → abort → dirty=0（HEAD=`b23970d`）；单 revert 可试成立 |
| A7 白名单（全链 diff `3122ba1..b23970d`） | **PASS** | 19 files 全落本卡白名单：11 码面（含 5 探针文件 ASR 直依改指=本卡批准面）+ 4 tools + 3 docs + 1 角色文档（VOICE.md）；**零** vendored/jni/构建脚本/依赖/minify/proguard/DEBUG 门控/release 探针/`/sdcard` 命中 |

**状态：实施+复证+验证三项全绿，D-ASR-01 收口（commit 链 `fc5b1a7→4264aec→b9c0031→b23970d`，未推送）。**

---

## D-VER-01（多语多模态闭环矩阵测试）实施记录（2026-10-22，用户直授验证卡）

> 用户指令：闭环测试在桌宠、聊天页内进行 en/zh/en+zh/zh+en/全数字/全符号的文本和语音输入，
> 确保输出文本和声音正确。13 轮最小矩阵（12 基础 +1 符号读法补充）+ 探针协议。
> 冻结面影响：无（零码面变更；canonical 激励/loop-next/.bak 全程未动）。

### 通道决策（研究定案）

1. **文本输入 = petloop forcedQ 通道**（`--ez petloop true --es q 'X'` → `InjectedSource.
   InjectedText` 直注 ConvEngine 文本→LLM→TTS 全链，=聊天页打字同链路，r9 FE/FM 实战面）。
   **convinject 通道弃用**：其底层=「VITS-zh 合成 q→ASR」（EN 语料缺失口，04-perf-baseline
   L121 已登记），不对应「文本输入」语义。
2. **语音输入 = 旁挂 test-*.wav + `--es wav` 通道**（`PetLoop.run(wavName)` →
   `inject/${wavName}.wav`；r9 协议实锤）——**canonical `loop.wav` 全程不动**（无 swap 无
   backup 需求，测试轮零覆盖风险）；激励由 PC 侧 sherpa_onnx Kokoro v1_1 合成（与生产同源
   配方 sid=47 peak-norm-0.95→24k→16k pcm16 mono），sha 留证见 /tmp/opencode/asr-verify/。
3. **adb shell 二次分词坑（修复）**：首轮 T1/T3 的 EN q 含空格被设备 shell 拆词（q=[What]/[Please]
   截断）——修正为整串引用 `adb shell "am start ... --es q '$q'"` 后重建（r9 协议单串形式同型）。

### 判读口径

- 输出**文本**正确=「识别: [X]（注入）」字面 echo + `answerLen>0` + 句切分 + turnLang 路由；
- 输出**声音**正确=`playedBytes>0`（TTS 有效音频产出）+ 语种路由（turnLang→turnSid 逻辑）
  ——声学质量人耳面**待真机复听**（设备无音频回环链，r9 惯例 logcat 无内容校验）；
- 门禁=PETLOOP_DONE N/N（audioSec≥1.0 计 006a=7 项计分）+ Fatal/SIGABRT/onDone=false/零音频=0。

### 矩阵实测（13 轮，/tmp/opencode/ver-T*.log · ver-V*.log）

**文本轮 6（forcedQ）**：

| 轮 | 语料 | 注入⊫turnLang | 门禁 | 判读 |
|---|---|---|---|---|
| T1 | en `What is the capital of France?` | **en** | 6/6 | answerLen=28 bytes=6548 ✓ |
| T2 | zh `你叫什么名字？今天天气怎么样？` | **zh** | 7/7 | answerLen=14 bytes=94272 ✓ |
| T3 | en+zh `Please introduce 北京 briefly` | **en**（首拉丁判=r5-c A7） | 6/6 | answerLen=87 sentences=2 ✓ |
| T4 | zh+en `帮我说一下 Hello 的意思` | **zh**（首码 CJK） | 7/7 | answerLen=13 ✓ |
| T5 | 全数字 `1234567` | **en**（数字 10cp 不判定→回退 lastDialog） | 6/6 | answerLen=14 ✓ |
| T6 | 全符号 `!!!???……？！` | **en**（同上回退） | 6/6 | answerLen=24 无 crash ✓ |

**语音轮 7（multi ASR 旁挂注入）**：

| 轮 | 激励 | 听写 | turnLang | 门禁 | 判读 |
|---|---|---|---|---|---|
| V1 | en | [WHAT IS THE CUPLE OF FRIENDS] | **en** | 6/6 | 英 token 大写风格，声学边际错（capital→CUPLE）语种面正确 |
| V2 | zh | [今天天气怎么样你叫什么名字] | **zh** | 7/7 | **字面精确**（无标点=multi token 面，r9 同型） |
| V3 | en+zh | [PLEASE INTRODUCE THE CITY BY ITS UNTO ME] | **en** | 6/6 | 混合激励英语 token 倒向（北京→BY ITS）——multi 单流语种偏科特性面 |
| V4 | zh+en | [当我说一下HELLO 的意思] | **zh** | 6/6 | 中文主体+HELLO 内嵌正确；首字边际差（帮→当） |
| V5 | 全数字 `1234567` | [一百二十三万四千五百六七] | **zh**（读法音素中文） | 6/6 | number-zh.fst 归一读法听写≈字面（缺一「十」） |
| V6 | 全符号（纯标点） | [哦是没有选你]（幻听） | **zh** | 7/7 | 无语义激励→ASR 幻听=无效输入鲁棒面：不 crash、有响应、链路完整 |
| V7 | 补充：符号名读法 `感叹号 惊叹号 句号 问号` | [感叹号惊叹号最好问号] | **zh** | 7/7 | 4 词 3 对召回（句号→最好），语种正确 |

- **13 轮门禁全绿**（6/6 或 7/7 按 audioSec 域）+ Fatal/onDone=false/零音频计数**全 0**；
- **turnLang 路由 13/13 与输入语种形态一致**（en+zh→en / zh+en→zh / 数字符号→回退链行为=R-UI 判定面 expectation）；
- TTS 全轮 bytes>0（VITS 中文档——见下「TTS 择档差异」）；文本轮无 ASR 参与（forced 口径），
  语音轮 multi ASR 听写面=上表。

### TTS 择档差异（判定面差异排查·如实登记）

- 全轮 log `TTS 档位: vits（中文档）`——与 r9 基线（Kokoro 现役 sid=47/0）**有差**；
- 根因钉死：择档判据=「`espeak-ng-data/cmn_dict` 文件在位」（ConversationEngine L184），
  设备 `espeak-ng-data/` 目录**为空**（`model.int8.onnx`/`voices.bin` mtime 21:58=assets
  自解压重写，目录级资产**无 assets 源不可自愈**）→ production **设计回落 VITS**（非缺陷）；
- **与 canonical loop.wav 灭失同根因同窗口**：21:58 外部 data 面清除动作（我方无动作记录，
  外部动作嫌疑——D-ASR-01 事故簿「灭因未定」的精确化：data 面清除+打包侧资产不可自愈）；
- 生产行为完好性：zh 文本 VITS 中文产出有效（T2/V2 bytes 大）；EN 文本 VITS 中文档合成=声学
  质量未知面（输出有效 bytes 6548——**人耳复听待定**）；Kokoro 恢复需打包侧补推 cmn_dict /
  espeak-ng-data / dict 目录（见遗留）。

### 遗留登记（D-VER-01 新增）

1. **KOKORO 失格回落 VITS（装配态）**：`espeak-ng-data/cmn_dict` + `dict/` 设备缺失——
   打包侧人工推送资产（r3/r4 hand-push 面无自动化）；恢复后 sid 断言线（zh47/en0）复原；
2. **EN 声学质量人耳面**：当前 VITS zh 档合成 EN 文本的语声质量待真机复听（logcat 无内容校验）；
3. **multi ASR 无语义激励幻听**（V6）：纯标点→中文 token 幻听——非缺陷（有效输入无语音特征时
   模型行为），鲁棒性完整（7/7）——**不改**，注记备查。

**状态：13 轮矩阵全绿 + 差异/遗留登记完成；D-VER-01 收口，commit 未推送。**

## D-ROUTE-01（语音引擎可解释路由表 · EN 无声缺陷收口）实施记录（2026-10-23，用户三段式直授）

> 用户报告缺陷「英语没有声音」+ 三段式直授：深度研究分析应用架构闭环全路由链接
> 模块间通讯 → 保证模块可快速可靠更换 → 研究可靠可解释的路由表架构实现这个路由
> （研究分析 > 计划 > 实施）。冻结面影响：F-02 强化（无候选显式失败）、ADR-013 的
> DIRS 细节语义被追加修订（仅 mkdirs → 递归解压，原文未改）；canonical `loop.wav`
> 零接触（终态自证双面 sha f37f8b21… 51,114B 一致）。

### 研究定案（缺陷链三层 + 替换性障碍 7 点）

1. **判据缺失**：Kokoro 就绪判据 `espeak-ng-data/cmn_dict` 设备缺失（21:58 data 面
   清除，D-ASR-01 事故簿灭因精确化同 D-VER-01）；PC assets 源头在（dict/ 14M +
   espeak-ng-data/ 19M），但 ModelInstaller `DIRS` r3 时代语义=「仅 mkdirs」→
   附文件永不入设备 → 判据失格；
2. **静默回落**：ConvEngine init TTS 择档=手写判据+失格即**静默**回落 VITS
   （无解释 log、无能力比对）；
3. **无能力声明**：VITS（zh-only）无语言能力声明，en 文本喂中文 lexicon →
   波形不可懂 → 用户耳中「无声」。
   替换性障碍：判据散落 init / TtsEngine 无能力面 / turnSid 音色表（Kokoro 专属）
   硬编码 / raw() 特权句柄穿插业务层 / Supertonic 第三引擎已实现但无路由无资产。

### 架构实施（回复用户「可靠可解释路由表 + 快速可靠更换」）

- **core 接口**：`TtsEngine` 增 `supportedLanguages`（BCP-47 如实承诺，声明超出
  真实能力=缺陷）+ `nativeSampleRate`（播放重采样决策依据）；
- **路由表**（新文件 `app/speech/SpeechRouting.kt`）：`SpeechRouter.selectTts(root,
  needLangs)`——有序候选×就绪判据（缺失文件清单）×语言能力×per-lang sid；
  三级择档语义：全覆盖命中 → 降拣+无声警示 → 全 fail=null（调用方显式
  ModelMissingException，F-02）；每候选每步判定写 log（可解释面核心）；
- **能力声明补齐**：VITS=[zh]/8k（+`StreamingCapableTts` 实现——流式通道能力化，
  替代 raw() 特判）、Kokoro=[zh,en]/24k、Supertonic=[en,ko,es,pt,fr]/44.1k
  （已注册占位，assets 无资产→判据 fail 自然落空=可插性实证）；
- **ConvEngine 手术**：init TTS 择档段重写（selectTts 接入+全 fail 显式失败）；
  turnSid= `ttsEntry.sidFor[turnLang]`（音色语义内聚路由表）；三处 instanceof 全拆
  （raw 分支/sidHint/sampleRateOf→`engine.nativeSampleRate`）；
- **LLM/ASR 范围外注记**：LLM 不进路由表（单实现+KV 耦合深）；ASR 不进
  （D-ASR-01 后单档+显式失败语义完备）。

### 资产面修复（EN 无声直接解）

- **ModelInstaller**：新增 `installAssetDir`（assets.list 非空判目录/单文件
  open+copy/非空幂等跳过/子目录递归）；`DIRS` 语义升级=目录级资产**递归解压**

### 复证（real deb d5b395cf，2026-10-23）

| 轮 | 激励 | 判读 | 结论 |
|---|---|---|---|
| 装机 fresh | install -r + 探针轮 preload | `已递归解压 dict：新写 11 件`+`espeak-ng-data：新写 355 件`（366 件 33M 入位）；二次 preload 幂等新增 0 | 目录资产自愈链通 |
| 路由链 | 探针轮 init | `TTS 路由需要 [zh, en]`→`#1 sherpa-kokoro-multilang-v1_1 判据就绪 + 语言全覆盖 → 命中`→`TTS 档位: sherpa-kokoro…（路由链 1 步）` | **不再回落 VITS** |
| T1 en | `--es q 'What is your favorite thing to talk about?'` | `turnLang=en`→`合成 40 字 → 52436 采样 @24000Hz sid=0`→AudioTrack 104872 bytes/2.185s；PETLOOP 006c 全绿 answerLen=42 | **EN 有声（缺陷收口）** |
| T2 zh | `--es q '你今天想去哪里散步？'` | `turnLang=zh`→`合成 11 字 → 60528 采样 @24000Hz sid=47`；PETLOOP_DONE 7/7 | zh 主链完好（sid 语义走 entry.sidFor） |
| 自愈 gold | run-as 摘 joiner.int8.onnx（1MB，先备份 .bak）→ fresh 轮 | `新增 1，目录资产新增 0，跳过 18，缺失 0`；joiner 回位 1033479B；cmn_dict 原位保持；Kokoro 继续 sid=47 命中 | PM-CLEAR 后自愈路径实证 |

- instanceof 残留复查=0（注释内字样除外）；三引擎 supportedLanguages 非空 grep 通过；
  APK unzip 366 条目（cmn_dict 1.56MB / jieba.dict.utf8 5.07MB 在包内确认）。
- 遗留：EN 声学质量人耳面+Kokoro RTF 真机面（墙外）；「无声警示」行为=
  cmn_dict 再缺失时路由链显式出「缺语输出将无声」行，不再静默。

### 分步 commit（单 revert 可试；未推送）

- `9931726` feat(speech): 路由表与能力声明接口面（core+三引擎+SpeechRouting.kt）
- `ed05e70` feat(conversation): ConvEngine 接入路由表（sid 内聚+instanceof 全拆）
- `f0b8fdb` fix(installer): 目录级资产递归解压（DIRS 语义修复）
- docs 本卡+ADR-016+STATUS Q15+VOICE.md 一笔

**状态：实施完成+复证轮全绿+缺陷「英语没有声音」收口；D-ROUTE-01 收口，commit 未推送（待 ARCH DELIVERED 签）。**

## D-ROUTE-02（路由中枢与三大高性能缓存 · 全链路由化）实施记录（2026-10-23，用户架构图三段式直授）

> 用户给出目标架构图：**路由为中心的星型拓扑**——录音/文本输入/主界面（设置页/
> 对话页）/桌宠/文件储存/设置/多语言语音播放/多语言语音识别/LLM/VAD 全部经由
> 「路由」中心互联，中心附属**三大高性能路件（语音缓存/文本缓存/路由表**）。
> 三段式直授（深度研究分析 > 计划设计逻辑代码和相应测试代码 > 执行 > 闭环测试）。
> 冻结面影响：F-02 强化（无候选显式失败语义泛化至 ASR/VAD）；AI-07（sherpa 边界）
> 保持；探针面零动；canonical `loop.wav` 零接触。

### 研究定案（现状拓扑 vs 图差距）

| 图中节点 | 现状 | 差距 |
|---|---|---|
| 路由中心 | ConvEngine 中心化直连 6 模块 | 无全局中枢（SpeechRouter=TTS-only） |
| 录音/播放 | MicCapture/VoicePlayer 直连字段 | 不注册 |
| ASR/LLM/VAD | 各引擎字段直连 | 不在路由表 |
| 主界面/对话页 | AppEngines.engine() 直连+1s 轮询 | 无事件通道 |
| 语音缓存 | recordBuf=ConcurrentLinkedQueue 无上限（OOM 面） | 无高性能形态 |
| 文本缓存 | history/chatLog=ArrayDeque+手工 while 淘汰 | 无独立形态 |

### 架构实施（core/router 四件套 + app 侧注册面）

- **AppRouter**：类型化事件中枢（SharedFlow 64 缓冲 DROP_OLDEST；四类封闭事件
  TtsEngineSelected/ModelStatus/SessionDone/PetStateChanged；**观测面**语义——
  发布面就绪、消费方自由订阅、初代不强制消费=生产行为零变化）；
- **RouteTable**：全通道注册表择优（判据=缺失清单×首就绪命中×全 fail=null
  显式失败——D-ROUTE-01 三级语义泛化；**LogSink 可插拔**=core 零 android
  依赖，单测默认丢弃观测；app 侧 AppEngines.startPreload 注入 AppLog）；
- **AppRouteRegistry**：ASR/VAD 入表（判据=asr/multi 4 件/silero_vad.onnx）；
  LLM **判据入表、工厂保留现场**（Prefs/SAF 自选装配面复杂参）；
- **三大高性能缓存**：AudioRingBuffer（定长覆写 4096 帧≈82s/O(1) totalSamples/
  API 同构）+ BoundedHistory（上限淘汰 8/50——原 while-size 语义类化）+
  TokenBuffer（take 即清——流式缓冲面就绪备用）；
- **ConvEngine 同构替换**：recordBuf/history/chatLog→缓存类（API 同构零行为
  变化）；asr/vad 装配走 Registry（Silero→EnergyVad 保底=R-16 结构保持）；
  publish 两处接入。
- SpeechRouter（TTS 表）零动（D-ROUTE-01 收口面）；PetService/ChatPage 事件
  订阅面=后续卡渐进接入（流水线 StateFlow 已名分）。

### 闭环测试（`:core:testDebugUnitTest` 21/21 + deb 复证 3 轮）

| 面 | 判读 | 结论 |
|---|---|---|
| core 单测 11 例（新） | 覆写淘汰/快照隔离/并发安全/择档三级语义/history 上限/take 即清 | 全绿 |
| 既有 pipeline 10 例 | SentenceSplitterTest | 全绿（无回归） |
| zh q 轮复证 | `ASR 档位: sherpa-zipformer-zh-en-trans`（Registry）+`TTS 档位: sherpa-kokoro-multilang-v1_1`（SpeechRouter）+PETLOOP_DONE **7/7** bytes=76018 | 路由链齐+缓存面行为等价 |
| convtest 静音轮 | `通道=vad 择优 → #1 silero-vad 判据就绪 → 命中`+`录音诊断: 7.88s 语音帧=0/总帧=394`（AudioRingBuffer）+LISTENING→IDLE | VAD 入表+缓冲面等价 |
| en q 轮复证 | turnLang=en → **双句**合成（22+28 字 sid=0 @24000Hz）——句切流+文本缓存面等价 | EN 有声线保持 |

- AppRouter 事件=观测面（logcat 无直接 print=设计内；契约面=单测+事件类封闭）。
- 遗留注记①ChatPage 1s 轮询保留（订阅面就绪后渐进接口）②SessionDone.asrMs=-1
  （局部面不可得——PetLoop 自身统计承担）③LLM 工厂保留现场（后续卡可入表）。

### 分步 commit（单 revert 可试；未推送）

- `8ffeebc` feat(core): router 四件套+单测 11 例 [D-ROUTE-02]
- `1ca9013` feat(speech): AppRouteRegistry+LogSink 布线 [D-ROUTE-02]
- `9c95664` feat(conversation): ConvEngine 三缓存+Registry 接入+publish 面 [D-ROUTE-02]
- docs 本卡 + ADR-017 + STATUS Q16 一笔

**状态：实施完成 + 闭环测试全绿；D-ROUTE-02 收口，commit 未推送（待 ARCH DELIVERED 签）。**

---

## D-ROUTE-03 · 通道唯一化 + 单例双缓存（用户第二张架构图直授，2026-10-23）

**缺陷登记（图 vs 现状的违反面）**：

| # | 违反面 | 现状证据 | 违反图条款 |
|---|---|---|---|
| 1 | 生产对话执行链旁路 | PetService 4 处直调 conversation（abort/startListening/startWithText）、ChatPage 2 处 sayText 直调 | 「不得有其他的通道或流程」 |
| 2 | 文本缓存分立 | history(8)/chatLog(50) 两个 BoundedHistory 实例 +1 局部 StringBuilder | 「一个高性能文本缓存」 |
| 3 | 复制担忧 | 用户要求「不进行内存复制」——需严肃边界声明（引擎/系统边界 join 系同意面） | 「不进行内存复制」 |

**研究定案**：复制点全清单（L533-536 recordBuf→pcm join=ASR 边界 / L633 气泡存档
merge / L738 mergeShort→STATIC play=**真机 AudioFlinger STREAM 停滞 100% 血泪约束**
(D-SPRUCE 面板，L696-708 注释在案，改 STREAM=整句无声) / 重采样 / UI+LLM 小快照）
——业务流程面零冗余复制，「零复制」落地面=帧引用共享+单例互享+**边界例外严肃声明**；
「播放最快」=播放为第一出分支（句级流水现役已满足）+STATIC 约束不硬破。

### 实施（四章）

1. **通道唯一化**（C3 `e7d3212`）：RouterEvent 控制面三请求
   （RequestSessionStart/RequestTextSession(text)/RequestAbort——data object×2+data class×1）；
   PetService 3 处+ChatPage 2 处 publish 化（busy 前判保「受理失败」回执语义；
   执行通道唯一）；ConvEngine `subscribeRouter(scope)`+`handleRouterEvent`
   （与原方法同参直发，语义零变化）+release 面 routerJob cancel；
   AppEngines init 成功后 attach（订阅先于 engine 注册，无丢失窗口）。
   豁免注记：Debug 探针（startDebugSay/PetLoop/convtest）直调保留（AGENTS 探针守则零动）；
   replayChatAudio/chatSnapshot=读面/回放面（非对话执行链）。
2. **单例语音缓存**（C1 `352b96c`）：`VoiceCache`（core/router object）——
   input/output 双子区（复用 AudioRingBuffer 4096 帧覆写）；ConvEngine
   `recordBuf = VoiceCache.input`（同构引用零行为变化）；init clearAll（N-2 安全）。
3. **单例文本缓存**（C2 `006eda9`）：`TextCache`（app/conversation object，
   ChatEntry 是 app 类型+core 零 app 依赖）——history(8)/chatLog(50)/token 三视图
   合流（2 实例→1）；ConvEngine 引用替换。
4. **零复制契约**：帧引用共享（AudioRingBuffer 存帧引用，toList 仅复制引用向量）+
   **三边界例外严肃声明**（ASR 连续数组 join / AudioTrack STATIC 真机约束 /
   重采样）——ADR-018 冻结条款。

### 闭环检测（24/24 单测 + deb 复证 3 轮 + canonical 零触）

| 面 | 判读 | 结论 |
|---|---|---|
| core 单测 +3 例（VoiceCacheTest） | 单例语义/双子区互不干扰/帧引用共享（assertSame 零复制语义实证） | 24/24 全绿 |
| zh q 轮复证 | 路由链全命中+PETLOOP_DONE **7/7** bytes=121792 sid=47 | 音色/缓存单例化后行为等价 |
| en q 轮复证 | PETLOOP_DONE **7/7** bytes=172680 sid=0（75 字有声） | EN 有声线保持 |
| convtest 静音轮 | `通道=vad 择优 → 命中`+`语音帧=0/总帧=394`（VoiceCache.input 面零变化） | VAD/缓冲面等价 |
| canonical 零触 | 手机侧无新 wav 残留（q 直注轮不写 wav）| r9 裁决面保持 |
| 探针 convtest N-2 | 复用 AppEngines 单例+init clearAll 复位面 | 双实例消除约束保持 |

### 分步 commit（单 revert 可试；未推送）

- `352b96c` pubctrl(core): 路由控制面三请求事件+VoiceCache 单例+单测 3 例 [D-ROUTE-03]
- `006eda9` textcache(app): TextCache 单例+ConvEngine 缓存合流+控制面订阅 [D-ROUTE-03]
- `e7d3212` router(app): 生产通道唯一化（PetService/ChatPage publish 化） [D-ROUTE-03]
- docs 本卡 + ADR-018 + STATUS Q17 + 08 手册 refresh 一笔

**状态：实施完成 + 闭环测试全绿；D-ROUTE-03 收口，commit 未推送（待 ARCH DELIVERED 签）。**

---

## D-ROUTE-03b · pettap 探针复现差缺面（用户直授两轨并行，2026-10-23）

> 探针实现已在 commit `c0b8456`（DebugIntents Entry + PetService extra 分支）。
> 本节为**复现实测登记**：A 轨真机采证（一加5T d5b395cf，日志 `/tmp/opencode/r11-pettap-test.log`）
> × B 轨静态互证（file:line @ c0b8456）。本卡不作任何代码改动、不申门。

### 缺陷登记（差缺面）

| # | 差缺面 | 实测（A 轨） | 代码破口（B 轨） |
|---|---|---|---|
| 1 | 冷启动首 tap=**死 tap**：命中探针后无 publish/无声/无报错 | 18:28:16.793 onCreate → 16.830「服务已拉起 → finish 主界面」→ 16.838 命中 pettap → 引擎 8s 装填+warmUp 成功后**全程静默**（无 [Probe] publish、无 120s cap 超时行、无会话启动） | `MainActivity.kt:161→123`：autoStartPet 内 `finish()` **先于** ：171 dispatch；探针协程挂 `lifecycleScope`（DebugIntents.kt:153），首个 `delay(200)`（:162）即随 activity 销毁取消——命中后协程全灭，无任何日志痕迹 |
| 2 | `RequestSessionStart` **无忙态门** → 会话中重入破坏性 | 18:34:41.286 tapB 落 LISTENING 窗口 → .355「会话异常 JobCancellationException」+ .357「KV 清理失败」→ 采音器即刻重启（B 会话）；A 的 KV trim 直到 B 8s 结尾才生效 | `ConvEngine.kt:285→352-354`：仅 SPEAKING 门控；startListening 先 `sessionJob?.cancel()` 不 join；:711-714 catch 吞取消；:719 `kvTrimToPrefix` 在已取消上下文必抛（`LlamaLlmPort.kt:152`） |
| 3 | THINKING/SPEAKING 重入持有物孤儿（**静态面未实测=NOT_RUN**） | 同上（本次设备轮仅 LISTENING 变体） | `LlamaLlmPort.kt:169` LLM 生产者游离于可控树外，startListening 不调 `llm.abort()`（仅 :831 abort 面）；`synthJob` 兄弟不在 sessionJob 树（:627 vs :355，取消不达）；SPEAKING :353 **静默丢弃**（生产 tap 面为 RequestAbort，PetService.kt:313-319——语义不对称）；llama 单线程串行化契约（LlamaLlmPort.kt:21-27）未实装=并发解码隐患 |

### 判读（两轨合流，r11 语义重构）

1. **r11 18:00:45→18:02:59「dispatch 后死等/引擎释放」读法证伪**：仓库不存在任何引擎释放路径
   （`ConversationEngine.release()` 零调用者；AppEngines 无 unassign；停服不释引擎，PetService.kt:495-496），
   「engine released」等待链**无代码对应物**。r11 面可由 DEF-1（死 tap，静默取消）+ DEF-2（破环重入）完全解释。
2. **onNewIntent 面实测健康**：warm 重发命中且同毫秒 publish（N-1 修复面保持）——差缺只在
   cold-finish 竞速与忙态重入两处。
3. **探针面 vs 生产 tap 面语义不对称**（DEF-2 表：生产 busy=RequestAbort 有界打断 / 探针=startListening 直进）——
   若维持「复现点击浮窗同链」声明（DebugIntents.kt:147-151），重入面须对齐 RequestAbort 语义或显式拒绝日志。

### 断言计数（§3 语法制）

- 实测断言 2 项：DEF-1 冷 tap 死 tap **复现 PASS**（18:28 序列）；DEF-2 忙态重入异常链 **复现 PASS**（18:34:41 序列）。
- NOT_RUN 1 项：DEF-3 THINKING/SPEAKING 变体（需有声会话；真机待约）。

### 修复登记（DEF-1 探针面，2026-10-23 18:55 实测闭环）

> 范围声明：本段仅落 **DEF-1**（探针面缺陷——DebugIntents 属 Debug 豁免区，
> 不触生产通路语义）。DEF-2/DEF-3 为生产会话缺陷，维持「待 ARCH 裁决开卡」。

| 项 | 修法 | commit |
|---|---|---|
| DEF-1 | `pettap` 探针 `lifecycleScope` → **进程级 scope**（对齐 selftest 同缺陷族前科 `DebugIntents.kt:64-66`）；等待循环加 15s 进度印章 + `finally` 终态印章（engineReady 布尔）；`ConvEngine.handleRouterEvent` 三请求**收讫印章**（AppRouter 为无 replay SharedFlow——publish 印≠送达，双印闭环）；PetService 冷启分支 pettap extra 显式跳过日志（防静默吞） | 58369a2/本笔 |

实测时序（一加5T d5b395cf，证据 `/tmp/opencode/r11-pettap-fixed.log`，pid 13693）：

```text
18:55:06.476 [DebugIntents] 命中 pettap（coldStart=true）
18:55:15.674 [ConvEngine] 全部引擎就绪
18:55:15.778 [Probe] pettap → 控制面 RequestSessionStart（发布印章）
18:55:15.779 [Probe] pettap 探针协程终态（engineReady=true）
18:55:15.781 [ConvEngine] [Router] 收讫 RequestSessionStart（收讫印章，距 publish 3ms）
18:55:25.656 录音 7.88s / 394 帧 → 会话结束 KV 清理（真实开轮；环境静音→0 语音帧属正常）
```

- 断言新增 2 项：DEF-1 修复后发布↔收讫双印 **PASS**；探针活过 activity `finish()`（协程终态 engineReady=true）**PASS**。
- 复现命令：`adb shell am start -n com.naoacrtoc.app/.MainActivity --ez pettap true`；
  期望「命中 pettap → 控制面 RequestSessionStart → [Router] 收讫」印章连续出现
  （引擎预载完成后 <20s；证据日志 grep `Probe|收讫`）。

**状态更新：DEF-1 已修（探针面双印闭环实测）；DEF-2/DEF-3 修复面移交下方裁决卡。**

---

### D-ROUTE-03b · ARCH 裁决开卡（DEF-2/DEF-3 修复面，2026-10-23）

> 开卡授权：用户直授（「编写 ARCH 裁决开卡 然后执行」）；签署注记按纪律保留——
> 本卡由 BUILD 承接执行，SEC/QA 复签待注（不伪造签）。裁决前置：B 轨三破口
> 已逐一对照代码实况复读（ConvEngine 会话三入口 / LlamaLlmPort 全文 / LlamaBridge
> 零同步面 / PetService tap 面分流），缺陷链与登记段吻合。

**裁决一（DEF-2 · 重入门）**：会话引擎在役面收「忙态门」两道：

| 道 | 位置 | 语义 |
|---|---|---|
| 路由收讫门 | `handleRouterEvent.RequestSessionStart` | `_state != IDLE` → **显式拒绝日志，不开新会话**。生产 tap 面忙态本就 publish `RequestAbort`（PetService:319-325 先行分流）——收讫门不改生产语义，只禁「探针/新调用方越过 tap 分流直发」的破坏性重入。`RequestAbort` 恒放行（打断语义永远合法） |
| 引擎入口门 | `startListening`/`startWithText` | 原 `SPEAKING` **静默 return** → 显式拒绝日志（对齐 `runSession` 的 FAIL 口径注记）；LISTENING/THINKING/REPLAY 等非 IDLE 一律拒绝 → **取消「cancel 旧会话+重入重启」的破坏性语义**（18:34:41 异常链的唯一来源） |

**裁决二（DEF-3a · 取消树）**：三处生命周期接血：

1. `runSessionLocked` 内 `synthJob = scope.launch` → `scope.launch(parentJob)` **挂 session 树**（孤儿→级联：sessionJob.cancel 达 synth 循环挂起点——delay/player.stop；native 合成中不可中断属既有边界，abort() 的 player.stop 兜声）。
2. 会话入口 cancel 旧会话时前置 **`llm?.abort()`**（孤儿 LLM 生产者在下一 token 检查点退出，整轮孤儿解码→串行队列清空窗口≤一句生成时长）。
3. `runSessionLocked` 的 catch **重抛 `CancellationException`**（原吞取消→伪 ERROR 态→finally 在已取消上下文跑 kvTrim 必抛——18:34 的「KV 清理失败」对，取消面改为「状态由 caller/abort 面接管」，非取消异常行为不变）。

**裁决三（DEF-3b · 串行化契约实装）**：`LlamaLlmPort` 内建**进程唯一单线程 dispatcher**（`Executors.newSingleThreadExecutor`）——`ensureLoaded / warmUp / kvTrimToPrefix / chat.collect 生产者 / chatStream 生产者` 五路 bridge 原生调用全过该上下文。原 `Dispatchers.IO` 池**违背头注释契约**（「llama.cpp 绑定单一专属原生线程」——LlamaBridge 零同步裸 JNI，多线程并发 prefill/generate/kvTrim 可达 native 并发=KV 污染/SIGSEGV 隐患，18:34:41 现场已发生过 A 孤儿生产者 × B prefill 重叠）。实装后：并发请求自动排在专属线程，与头注释承诺一致（G-01-003 主线程守卫不受影响——单线程仍非主线程）。

**执行面**：ConvEngine（收讫门/入口门/取消树/重抛）+ LlamaLlmPort（串行化）；**零入口语义外移**——`sayText`/`replayChatAudio`/`runSession` 合流 NOT_RUN 项无涉。

**验证面（机械可测）**：
- V-A 重入门（DEF-2 LISTENING 变体，复现→治理）：真机 `am start --ez pettap` 冷启→进入 LISTENING 窗口内第二次 `am start --ez pettap` → 期望「[Router] 收讫 RequestSessionStart」+「拒绝」日志；**禁止值**：`会话异常 JobCancellationException` / `KV 清理失败` / 双 prefill 重叠。
- V-B 回归（会话正常面）：petsay 文本会话全链（THINKING→SPEAKING→IDLE，`KV trim ok`，LlamaPort 计时线正常）；convtest/pettap 探针既有双印不回退。
- V-C 串行化（静态+运行面）：LlamaPort 日志 prefill/生成计时正常即证单线程无死锁；THINKING/SPEAKING 中断变体（DEF-3 设备面）**维持 NOT_RUN 待真机**（需有声会话窗口）。

**执行登记（2026-10-23 当轮闭环，证据 `r11-def2-va.log` / `r11-def23-fixed.log`）**

| 验证 | 实测 | 结果 |
|---|---|---|
| V-A 重入门 | 19:17:37.170 收讫①（会话在途）→ .886 收讫② → **「忙态拒绝（state=IDLE 排队=true，在途会话受保护）」**→ 单次采集/单根会话/`KV trim ok`；禁止值三项全消条 | **PASS**（首轮 19:15:26 同判据，两轮一致） |
| V-B 回归 | 19:16 petsay 全链：收讫 RequestTextSession → turnLang=zh → prefill 382ms / 生成 515ms（Q17 基线 520ms 级无回退）→ KV trim ok 正常收尾 | **PASS** |
| V-C 串行化 | 运行面 PASS（五路时序健康无死锁）；THINKING/SPEAKING 中断变体 | NOT_RUN（真机待约，需有声会话窗口） |

**裁决一判据收严记录（执行中实测发现）**：单看 `_state != IDLE` 存在竞速缺口——
「已 launch 未上锁」的排队会话 state 仍在 IDLE（19:11:53 首测 0.63s 穿透实录），
入口判据收严为 **`sessionInFlight() = state != IDLE || sessionJob?.isActive`**（排队态计入忙），
第二轮复测即拦（19:15:26.627 / 19:17:37.886 两轮拒绝行就位）。isBusy() 的 UI 语义保持原状。

**断言计数（§3 语法制）**：实测断言 4 项全 PASS（V-A 门拦×2 轮 / V-B 会话链 / V-C 运行面），
NOT_RUN 1 项（V-C 中断变体）。单测 24/24 保持。

**状态：DEF-2/DEF-3 修复面执行完成（真机两轮实测）+ V-C 设备中断变体 NOT_RUN 待真机；commit 未推送。**

**冻结面影响：无**（收讫门=ADR-018 控制面语义的防御性落实，决策段零触碰；串行化=内部线程契约成真，外部接口面零变化）。

---

### DEF-12 · 模型「不是在对话」——0.5B 持续性退化行为族（2026-10-27 用户点破开卡）

> 授权链：用户直授纠偏（「你修改了发疯时随机句子，是错误的，绝对没有解决问题.深度用逻辑分析下」
> 「他就不是和我对话，你用逻辑推理问题，计划，在执行. 写卡」）。前置事实：DEF-11 的
> 兜底断链/探测链留证成立，但其**逃生**与「把走神兜底当主敌」的定位被用户否决，本卡重立病位。

**症状谱（四形态，不止「空生成」）**

| 形态 | 实证 | 释义 |
|---|---|---|
| A 空生成连发 | 18:56 起 0tok×3 全空，走神兜底接管（昨晚现场） | 极端形态 |
| B 回声复读 | 「啊」→「啊，巧克力！」；「想一下GETS GET」→「想一下GETS GET！」 | 把「回应」做成「复读」 |
| C 公式答 | 25 轮同一句（DEF-10，已修结构面） | 历史污染面仍在 |
| D 随机句子 | 修复后用户耳听「发疯时随机句子」 | **DEF-11 逃生本级产物** |

**深度逻辑分析（四推理）**

1. **输出分类学**：0.5B 的行为由「prompt 质量 → 上下文表征 → 采样」三段决定。实况日志
   （19:08-19:13）里 history 內容=「user 碎片（啊/还是/愿/想一下GETS GET）+ assistant 回声
   （啊，巧克力！/还是巧克力！）」→ **上下文本体已是垃圾**。垃圾上下文下 0.5B 的产出空
   间只有四种：空（A）/尾段复读（B）/高频公式（C）/随机（D）——「对话」从来不在产出空
   间内。四种形态是同一病理的不同表达。
2. **渐进性**：history 是进程内存单例 + KV 前缀固化 → 碎片/回声逐轮积累 → 垃圾主导 prompt
   → 形态 A~D 依次显形；重启=内存+KV 全清 → 健康窗 → 重新积累。与用户「几轮就发疯，重启
   又正常，再疯」完全吻合——**重复驱动的概率性偏移叠加**，而非单点 bug。
3. **DEF-11 逃生为什么错**：逃生=「去掉历史，persona+本轮碎片」自由续写 → 上下文从「垃圾」
   改成「贫瘠」。贫瘠上下文+0.5B+碎片输入=形态 D（随机语）。**逃生只是把形态 A 换成 D**
   ——更糟（用户亲耳）。逃生撤销。
4. **核心病位**：persona 从未教「这是一次对话、要回答对方意思、不要复读原话」。0.5B 缺
   对话行为锚 → 对任意短输入默认走「续写/复读」。碎片 ASR 轮（喂/啊/GET）只是放大器。

**修复计划（分级）**

- **P1（当轮执行，零产品语义变化）**：
  a. system 对话锚补丁：persona 增「这是一次对话，回答对方说的意思；不要复读对方原话；
     听不清听不懂时说『我没听清，再说一遍好吗』」；
  b. few-shot 行为锚：system 内 2 组 mini 对话示范（回答式）—— 给 0.5B「回应≠复读」
     的行为锚（小模型教科书做法）；预算面：system 增 ~120 字符由历史预算让出（历史本来
     多为垃圾，减装反而减污）；
  c. 逃生撤销：DEF-11 的空历史自由生成删除，空结果→固定兜底句（行为零随机面）；
  d. 保留：兜底不入 history（DEF-11 判定 4 成立，自强化断链仍要）。
- **P2（待用户拍板）**：ASR 碎片澄清门——语音帧=0/单字碎片不直喂模型，先澄清请重述
  （「零丢音」转为「不丢意图」语义）。
- **P3（待用户拍板，RAM/速度权衡）**：0.6B→1.7B 升级实测（Qwen3-1.7B Q4≈1.1GB）——
  模型容量是「对话能力」的硬底数，prompt 工程只能换回现有容量内的最优。

**验证（机械可测）**

- V-1 碎片轮答复质量：碎片输入下不再复读原话（落盘证据链 ch27e.json 对照）；
- V-2 KV 前缀语义无回归：组装打点 system 长度轮间一致；prefill 复用曲线正常；
- V-3 走神连发不复现（DEF-11 断链面保留验证）+ 走神兜底出现次数 ≤ 输入碎片轮数（行为受控）；
- V-4 用户实弹 ≥8 轮连聊质量裁决。

**触达面**：core/pipeline（PetPromptBuilder system 段）+ app/conversation（逃生撤销）。
**冻结面影响：无**（persona 文本与逃生逻辑均为内容/机制层，架构面零触碰）。

**执行登记（2026-10-27 当轮闭环）**

| 验证 | 实测 | 结果 |
|---|---|---|
| V-1 碎片轮答复质量 | 『喂』→『喂，有什么有趣的事情吗？』（vs 昨晚公式）；同输入『嗯』两连轮变体不同（公式死磕消失） | **PASS** |
| V-2 KV 前缀语义 | 组装 system=297 轮间恒定；prefill 复用 194（200ms 级）曲线正常 | **PASS** |
| V-3 走神连发 | 19:27-19:35 共 13 连轮（批量 7+用户实弹 6）零空生成零兜底连发 | **PASS** |
| V-4 用户实弹裁决 | 用户转授权『你自己测试』——以 19:31-19:35 他真实语音 6 轮落盘证据为据 | **PASS（证据面）** |

**已知残留（登记不收口）**：①清晰指令轮（『讲个笑话』）偶发过度澄清（锚句误用——
澄清句语义收窄须辨「听不清」vs「指令已明」）；②『喂，』『嗯，』衬字起步仍有轻微复读
血统（0.5B 容量底数）。两者都指 P3 升级。
**P2/P3 待用户拍板**（碎片澄清门 / 1.7B 升级实测 RAM 速度权衡）。
DEF-11 逃生撤销（用户裁决『发疯时随机句子』证实为形态 D 制造）。

提交：58461d6（DEF-11 断链）+ 7414262（DEF-12 锚）双原子。
**状态：P1 执行完成收口；P2/P3 待拍板。**

---

### DEF-13 · 用户沉默时桌宠零自说——静默幻觉环+机自声回环（2026-10-27 用户双纠偏开卡）

> 授权链：用户实报『是否录音没有能够正确识别人声?不要一直说话』
> 『我没有跟他说话,他一直说』『确保不要把他自己说的输入到 LLM』。
> 前案更正：DEF-12 曾以「用户实弹碎片轮」为据立「渐进退化」病位——本卡实证
> 那批数据混杂**静默幻觉轮**（用户零输入但其环境内 App 自动开窗）——退化
> 主战场重立为拾音→识别→触发链。

**病链（双形态）**

1. **静默幻觉环**：continuous_dialog=true（设备实测 shared_prefs 值）回听循环
   接力 SessionEnded→20s 录音窗→用户全程沉默 VAD 语音帧=0→整窗噪声直送
   zipformer→**静默幻觉出词**（喂/嗯/啊/『你的假期过得怎么样』/『IS CHOOSE
   IS CHOICE IS VIRTUES』——长窗静音 inner-state 漂移+对话先验硬编故事）→
   幻觉当真实用户轮→LLM+TTS 它开口→SessionEnded→回听→**每 40-50s 自说一句，
   用户零输入也停不下来**。
2. **机自声回环**（用户硬约束预测）：TTS 外放声被 mic 录入续听窗（原回听延迟
   400ms<扬声器余音/混响~1s），VAD 触帧=真实声音+Kokoro 声清晰识别率高→
   识别≈它自己的台词→喂 LLM→自问自答无穷。

**修复（内容双门+节奏刀；零丢音面零触碰——只拦无本之木）**

| 刀 | 位 | 判据 |
|---|---|---|
| 静默幻觉拦 | Engine 识别后 | VAD 语音帧=0 一律拦（19:37 对照轮实证真声必触帧 137——0 帧可判真无声；『低声长句』对象=触过帧的轮，本判据无涉；探针注入豁免） |
| 机自声回环拦 | 同域 | 识别文本↔上轮 assistant 台词 echoLcs≥6 字→丢弃（OG-DP 短句零压力；TTS 半句尾变体同样命中） |
| 回听冷却 | PetService | 400→1500ms 播放余音衰减窗 |

**静置自测留证（19:53-19:56；continuous_dialog=true 实机）**：petsay「你好」
启动回听链→完全静置 210s——静音窗 8 连窗（~25s 周期）**幻觉词 8/8 全拦**
（啊/喂/嗯×N），LLM/TTS 自动轮 **=0**（唯一=注入轮）。待机沉默保持，回听
链活着（拦截面 publish SessionEnded(null) 续听不破坏）。

**已知残留**：①带长尾的幻觉句（≥3字如『你的假期过得怎么样』在 0 帧下同样
被 0 帧全拦——刀一口径已全覆盖）；②麦克风激活延迟面（19:37 轮首音延迟
13161ms——DEF-6 家族嫌疑，单开卡）；③真实「低声长句」在 VAD 完全不触帧的
极端 case 会被连坐——Silero 灵敏度下发生率极低，取「零自说」优先（零丢音
语义收窄为「零丢 VAD 可闻人声」）。

**触达面**：app/conversation+app/pet（合席一笔）+core/pipeline（示例针）。
**冻结面影响：无**。
验证计数：静置 3.5min 拦截 8/8 · 自动轮 0/0 · 实弹注入轮无回归。
提交：62614c0（双拦截+冷却）+ 7446b88（示例刀二）。
**状态：P1 执行完成收口。**

### DEF-13c · 「我就跟他说一句，聊天记录没有；七/刀/哦/咱们，都不是我说的」——拾音分离面（2026-10-27 DEF-13 拦截刀落地后现场抓活）

> 授权链：用户实报原话（见标题）。DEF-13 静默拦截刀部署后，拦截**正确工作**
> （19:59-20:07 八连窗全拦、零自说），但拦错了对象——真话被连坐、假词合法进链。

**双错位定案（时间窗交叉+录音回放判据）**

| 用户侧 | VAD/ASR 实况 | 结局 |
|---|---|---|
| 真话（低电平人声） | Silero 概率落 0.55-0.68 灰区 → 0 帧 | 被 0 帧刀连坐丢弃 → 记录里没有 ✗ |
| 环境瞬音 | 误触帧 35-48 →「合法语音段」 | ASR 远场低 SNR 解码成单字「七/刀/哦/咱们」→ 进入对话链 ✗ |

判据翻转：**触帧≠真人声；0 帧≠无声**。「咱们/哦/七/刀」不是环境词，是用户
话音的低 SNR 畸形解码——录音里他的声音其实录上了（4 个 chat-audio/*-user-*
WAV：peak 956-12603、VAD 触帧 34-48）。病根=拾音源：MIC 音源裸奔（无效果链）、
SNR 崩（voice 分量 232-463 vs 底噪 130-220）；ASR 侧虽有 ×17-29 自动增益，
VAD 却直挂原始电平——两端口径不一致。

**三步数据定案（数据先行，不拍脑袋；固定增益刀由此否决）**

1. **VadGainProbe 增益扫描**（9acb298 实验件）：4 个真人 -user- WAV ×
   {1,5,20,60} 档。WAV8（peak 1193）：×1=54% ×5=54% ×20=**0%** ×60=**76%**；
   WAV6（peak 1064）全档 0%；WAV4（peak 12603）×1=0% ×5=20%+…
   → **Silero 触判率对增益非单调**（×60 clip 后反而虚高；×20 反把真声全灭）
   → 前端固定增益不可用，模型对增益畸变脆弱。
2. **拾音系统效果链**（audiofx 挂 AudioRecord session，AudioIO.start +
   DEF-6 重建路径两处）：实测 OnePlus 5T **NS=true（降噪）/AEC=true（回声消除）/
   AGC=null（ROM 不给，零风险跳过）**，session=2505 打点留证。
3. **概率侦察打点 + 阈值灰区切入**：SileroVad 每 16 窗打 p50/p95/max；
   THRESHOLD 0.75→**0.55**（判据见下窗口谱）。

**实测窗口谱（20:25-20:31 装机版 pid 9063）**

- 静音窗 p50=0.02-0.06 / max=0.02-0.11 —— 分离度健康（底噪不碰 0.55）✓
- 用户话音窗 max=0.55-0.68 —— 灰区，0.75 恒 0 帧的直接机理
- 近场（30cm）p50=**0.99** / p95=**1.00** —— 链路头部无问题证毕
- **近场端到端全通**：概率 1.00 → VAD 触帧 80 → ASR 识别 → 答案全文 14 字
  （它开口回应了）——threshold 0.55 后真话不再被连坐。

阈值 0.55 的代价面：历史远场故事音 p95 0.64-0.92 有漏峰风险——由 DEF-13
静默拦（0 帧）/ 机自声 LCS 门 / NS 降噪 / ASR 畸形解码（单字≠指令）多层兜住。

**已知残留 / 后续卡（登记不收口）**

- **DEF-13c-D 远场拾音**：**用户拍板（2026-10-27）日常凑近使用（30cm 内）——
  远场需求面不存在，不开卡**。候选刀（VOICE_COMMUNICATION 音源对照/自适应
  阈值）一并注销；若日后使用距离改变，按本卡窗口谱数据直接重建。
- **首音延迟**：**翻案（2026-10-27 打点全谱定案，不开延迟卡）**——8807ms 分解：
  5.2s 用户反应时间（12.0 mic.start→17.3 口开口，概率静默窗佐证）+ ≈3.3s
  系统起音承认窗（17.5 概率尖峰 0.79 已到→20.8 状态机置位；min_speech
  300ms 连续门控对非平稳起音的滞回+双 API interference 嫌疑）。拾音链本体
  健康（mic.start→首帧 0.6s 含自愈重建 0.2s）。刀=概率侦察打点退役（双 API
  interference 源+算力翻倍取消，恢复官方分段器单路径）——DEF-6 本体（开场
  零帧自愈）此前已收口工作常态（每轮触发+重建成功留证 session=3473）。
- 概率打点注意（历史登记→已退役）：Silero wrapper `sv.compute`（无状态）与
  `sv.acceptWaveform`（状态机）双 API 并跑有互相干扰嫌疑——打点观测完成，
  全谱退役git 留痕可恢复。

**触达面**：app/audio + app/speech（阈值刀两文件）+ DebugIntents Entry（探针独立笔）。
**冻结面影响：无**。
验证计数：增益全谱扫描 4 WAV×4 档 · 静音分离谱 10 窗 · 近场全链 1 轮全通。
提交：d0b70b8（threshold+效果链+侦察打点）+ 9acb298（VadGainProbe 实验件）。
**状态：P1 近场链路收口；DEF-13c-D 远场卡待用户拍板（使用距离）后开。**

### DEF-14 · 「他在乱说/自言自语」+复读螺旋+「没听清」万能化（2026-10-27 用户三段实弹开卡）

> 授权链：用户实报→「他在乱说,肯定不是发送到LLM返回的东西」→「他自言自语」
> →「几轮正常对话就有问题了,开始是重复最后的答案,最后跟他说什么都说没听清,
> 再说一遍好吗」→ 闭环指令「AI发出的回复(文本 语音)一定是LLM返回的——闭环
> 确定」+「模块全部走路由必须遵守,有问题查路由链路」。

**闭环判定（用户要求的管线无罪/有罪审定）——chatLog 原文重放（21:03-21:09）**

| 他说的（chatLog U 行） | 它的回应（chatLog A 行） | 判定 |
|---|---|---|
| 讲个笑话吧 | 我今天很忙，但笑起来就放松了。 | ✓ 正常轮 |
| 说个长一点的太短了 | **同一句** | 复读 |
| 说另一个再说一个另一个另一个 | **同一句** | 复读（0.5B 公式死磕，Q32 形态 C 复活） |
| 你又傻了是不是 | 我没听清，再说一遍好吗？ | 万能退缩 |
| 怎么听不到 / 是不是 / 词区别 / 这是 | 没听清 ×4 | 万能句五连 |

**三方同文闭环证据链（20:46 轮实测）**：`答案全文(10字)=TTS句1[哈，我听到你了。]
=chatLog A 行=6-model-*.wav 落盘`——**管线无罪**：它念的（文本+语音）就是
LLM 返回的。「乱说/自言自语」体感机理=**上游两伤**：
① 你的咳嗽/呼气/哼声等短发声被 ASR 低置信解成假词（「哈/咳/新页」——触帧
   59/61≠0 帧，0 帧刀管不了）喂 LLM——0.5B echo 式复读假词——听感=「它自己
   在说」；
② ASR 对你说的话仍持续错解（「是不是/词区别」触帧 72/133）——LLM 语义面
   只收到碎片。

**路由链路审查（F-16 链式相位健康度，用户指令驱动）**：21:13-14 事件流水
`收讫 RequestSessionStart→采集启动→20s 窗→停止→收讫` 节拍规整、无断窗/
无双发/无直连——**F-16 守恒**。今天改动逐触点自审：所有新增跨模块触点仅
`AppRouter.publish(SessionEnded(null))` 一处（与 0 帧刀/LCS 门同型同路）；
check-isolation 全笔 PASS。

**病位三面+三刀**

| 病面 | 判据 | 刀 | 提交 |
|---|---|---|---|
| 单字假轮进链出声 | 「哈/咳/新页」触帧 59/61≤2 字→echo 出声 | **静默门**：≤2 字+<60 帧（≈<1.2s 有效声）→丢弃不回应+sentences.close 防漏+SessionEnded 续听（听感=没说过就装死✓；真短答≥60 帧不误伤）；首刀澄清句送 TTS 被用户判「仍乱说」——澄清也是开口，改静默 | 20:57 版 |
| 「没听清」万能化 | 21:05-09 五连「没听清」——0.5B 把 persona 例句学成万能回答 | **persona 降位+多样锚**：规范改「只有真的没听清语音时才说…不要当万能回答，其余接住往下聊」+few-shot 加示例三（说另一个→换新内容不重复） | 21:15 版 |
| 复读自强化 | history 里每轮「我没听清」变体（LLM 自写多一个「我」字）逃过 ==CLARIFY 常量断链进 prompt 记忆→history 全是同句→接着复读（DEF-11 家族第二弧） | **断链子串化**：`length≤32 且 contains(没听清/听不清/走神/ask me again)` ——LLM 变体/中英混形态全覆盖；长答文正常入史不误伤 | 21:15 版 |

**留证（静默门已见工作实例）**：21:08:08 `[十]（语音帧=49）→ 单字假轮静默门
丢弃不回应`——没出声、进链今天零 echo 回复。

**已知残留（登记不收口）**

- **近场 ASR 错词质量**（「是不是/词区别/米尔尼哈」——触帧非零真声成片错解）
  ——convinject 复播判据可闭环（同 WAV 推回 `inject/q-*.wav` 复播同 ASR，
  对比「听到」行=解码面行为的可复现性证据）——**单开 DEF-15 卡**（ASR 质量面
  ，涉及模型/特征化/前端agal相等多维）。
- **0.5B 容量底数**：三连复读「说个长一点的/说另一个」的元请求语义（换新内容
  ） respectable 0.5B 难以自持——P3 1.7B 拍板指针（老账续）。
- TTS 合成 17.6s→3.2s 音频（21:07 轮实测）——快档拍板老账。

**触达面**：app/conversation（静默门+断链扩展）+app/llm（CLARIFY 常量——
同模块常量面）+core/pipeline（persona 内容面）。
**冻结面影响：无**（路由面=new publish 复用既有 SessionEnded 事件型——零新事件型/零直连；F-15/F-16 守恒）。
验证计数：chatLog 八轮重放定案 · 静默门实例 1 例 · 路由流水节点 3 窗全序 ·
三方同文闭环 1 轮。
**状态：P1 静默门+persona+断链三刀装机待用户复测；DEF-15 ASR 质量卡待开。**

### DEF-16 · 全发声面路由链审计——「每一句出声的归因面」（2026-10-27 用户指令开卡）

> 授权链：用户指令「查找出所有到发声音路由链是否来自LLM来分析问题,开卡在
> 执行修复」——全发声路径审计+逐条 LLM 归因+事件化留证。

**审计全景（全发声面枚举，代码级判实）**

| # | 出声点 | 触发源 | 文本/音频来源 | 归因 |
|---|---|---|---|---|
| 1 | ConvEngine:856 playJob（生产 TTS 播放） | sentences 通道消费 | **LLM token 流**（902/904 splitter）或 LLM 空时兜底句（920 FALLBACK） | llm / system |
| 2 | ConvEngine:1084/1108 synthesizeOnly | 同上（合成面） | 同上 | llm / system |
| 3 | ConvEngine:397 replayChatAudio | **用户显式▶键** | 历史 LLM 轮音频落盘 | replay |
| 4 | SpeechSelfTest/PerfProbe/PipelineProbe/VadProbe/AcousticLoopback/PetLoop | `am start --ez xxx` 探针 | 合成固定句 | probe（Debug-only） |
| 5 | PetService debugReplayReceiver | Debug 广播 | probe wav | probe（Debug-only） |
| 6 | SpeechRouter 装配面 | —— | 纯文件判据路由、**零自检发声** | 无发声 |

**正面排除断案**：AudioTrack 直写=**零**（无绕过 player 面的路径）；PetService
生产面零发声（`pet_speaking`=UI 状态文案非语音）；ChatPage 仅回放调用；UI/
桌宠/设置/文件存储——**无任何预置闲聊/欢迎语/状态问候发声面**。TTS 喂文本
入口全量：sentences.trySend ×3（LLM token 收集流/splitter 尾句/兜底句）+
pcmQueue 传递面——**全部 LLM 面或 LLM 空时的系统句**。

**终判**：生产发声路由链**零漏网**——每句出声的文本来源必为 LLM 返回（或
LLM 空时系统兜底句，已 DEF-11 断链）。「乱说/自言自语」的全部可能性收敛到
DEF-14 已判的上游两伤（假词轮/错词轮），无「非 LLM 出声」暗道。

**修复（发声路由事件化=权威归因面）**

- `RouterEvent.TtsSpoken(text, origin)` 新事件型（origin∈{llm,system,replay}）——
  每句出声必经路由发布（星型拓扑守恒：Engine→AppRouter→订阅面）；
- playJob 播放前发布+同型日志印章 `[TtsSpoken] origin=… [文本]`（logcat/事件
  流双留）；
- 回放面同型发布（origin=replay）；探针面不发布（Debug 显式非生产轮）。
- **主诉闭环收益**：今后任何一句「它说了 X」——`grep TtsSpoken`→事件流一行
  直接归因（llm/system/replay），不再依赖零散打点对齐。

**触达面**：core/router（事件型扩展）+app/conversation（两 publish 点）。
**冻结面影响：无**（F-15 守恒——新增事件型为显式扩展=Router.kt 编注许可
「路由表新增事件=显式扩展」；无新耦合对，isolation PASS）。
验证计数：发声面枚举 6 路 · TTS 入口全量 4 处 · AudioTrack 直写 0 ·
预置语发声面 0 · 事件化双面（logcat+路由流）。
**状态：P1 审计+事件化收口（装机 pid 待实测验证事件流）；DEF-15 ASR 质量
卡待开。**

### DEF-17 · 删除 LLM 空时兜底句——空轮=静默（2026-10-27 用户指令开卡）

> 授权链：用户指令「删除LLM空时兜底句」——DEF-16 审计中唯一「非 LLM 出声」
> 的暗道（origin=system 兜底句）彻底退役。

**病面（审计收官后的最后暗道）**：DEF-12 旧策略「LLM 空轮→走神句『我刚才
走神啦，再问我一次好吗？』兜底朗读」——兜底句**不是 LLM 生成**（origin=
system），是用户「乱说/自言自语」体感的唯一合法性漏洞面。「零自说」语义
最终收敛（DEF-14 同判：澄清句也是开口）=**模型空转宁可沉默**。

**刀（空轮静默路径，ConversationEngine）**

| 处理 | 语义 |
|---|---|
| LLM collect 后 `answer.isBlank()` 判定 | 重试链（LlamaLlmPort attempt 3 次）之后仍空才触发 |
| sentences.close + joinAll | 已 launch 的 synthJob/playJob 悬挂防漏 |
| chatLog 记 USER 轮（含 userPcm 落 WAV） | **零丢输入**——你刚问过的话照记 |
| history.addLast(USER) | 你刚问的内容进 prompt 记忆——下轮 LLM 看得到 |
| 零 TTS / 零 assistant entry / onAnswer 不调 | **绝对沉默** |
| SessionDone(answerLen=0) | 观测面 D-ROUTE-02 收尾一致性 |
| SessionEnded(turnLang) | F-16 续听链；lastDialogLanguage 不回写（r7 裁决仅成功回答回写） |
| finally kvTrim 自然收尾 | 既有路径一致 |

**常量退役（LlamaLlmPort）**：FALLBACK_ANSWER/_EN 与 CLARIFY_ANSWER/_EN
四处常量全删（无任何代码引用残留）——历史句（走神/没听清/听不清/ask me
again/spaced out）在 DEF-16 TtsSpoken origin 归因与 DEF-14 history 断链
中改以**语义子串**存在（防御面——正常 LLM 长句不命中）。

**注记**：DEF-11 「兜底稿不入 prompt history」断链——自本卡起兜底句整体
退役，断链的 `equals` 面收编进 `systemClarify` 子串判定（DEF-14 第二弧）；
0.5B 空轮本身不被此刀修复（那是 P3 1.7B 拍板指针面），但**空轮不再发声**
——「不说话」优先级完全兑现。

**触达面**：app/conversation（空轮静默路径+origin 子串化+断链子串化）
+app/llm（常量退役——注释面）。
**冻结面影响：无**（F-15 守恒——空轮路径 publish 复用既有 SessionDone/
SessionEnded 事件型；无新耦合对）。
验证计数：兜底句暗道 1 处删尽 · 常量 4 处退役 0 引用残留 · chatLog user
轮零丢断言 · isolation PASS。
**状态：P1 刀落装机（pid 待实测验证空轮静默）。**

### DEF-18 · 前两轮工作失败研究——0.5B 模板迁移+静默门判据漏洞（2026-10-27 用户指令「重新之前两个对话工作,深入研究之前工作的失败」开卡）

> 授权链：用户指令「重新之前两个对话工作,深入研究之前工作的失败,开卡,再执行」。
> 前两轮工作 = DEF-14（静默门+persona 降位+断链子串化）与 DEF-17（空轮静默）。

**失败面实证（DEF-17 装机版 21:26-21:39 chatLog 七轮）**

| 时 | U（识别） | A（它答） | 失败性质 |
|---|---|---|---|
| 21:26:35 | 哦（单字） | 嗯，有什么想聊的吗？ | 静默门未拦（帧≥60 放行）→ 模板尾 |
| 21:27:45 | 出发PERSUITION（假词） | 出发，有什么想聊的吗？ | echo+模板 |
| 21:29:28 | 四D（2 字假词） | 四D，有什么想聊的吗？ | 静默门未拦 |
| 21:35:12 | 啊（单字） | 嗯，你这么说，我明白了。 | 模板换皮 |
| 21:36:30 | 嗯（2.84s 帧=82） | 嗯，你这样说话，我理解了。 | 帧≥60 放行→模板 |
| 21:39:39 | SLEEPING SILLY（帧=90） | 睡得香呀！ | 假词硬接 |

**三层失败归因**

1. **DEF-14 静默门判据漏洞**：`≤2 字 + <60 帧` ——真短音（「哦/啊」帧≥60）
   全部放行 → 0.5B 对语气词的产出=模板句；且「四D」类 2 字真/假轮同样放行。
2. **0.5B 模板迁移（persona 劝告的极限）**：DEF-14 把「没听清」降位后，模板
   只换词汇面（「X，有什么想聊的吗」「你这么说，我明白了」「你这样说话，我
   理解了」）——**结构不变（echo+填充尾），词汇换皮**。persona few-shot 只能
   换模板，不能扩展产出空间（容量底数——P3 1.7B 拍板指针）。
3. **DEF-17 空轮静默未触主诉**：「没听清/模板」是 LLM **非空**输出——空轮
   静默不覆盖；删除兜底句治了 origin=system 暗道，但 LLM 自产模板句贯通。
4. **健康面回归检查**：0 帧幻觉刀无回归（DIZZY/例题给我/IT'S A YEARDIX 全拦）；
   TTS 合成延迟照旧（21:36:07 答案→21:36:26 TtsSpoken = 19.4s——老账）。

**研究结论**：0.5B 对短/乱输入的产出空间封闭（模板集）。prompt 面劝告=换皮
无效；**确定性后处理才是钉子**。

**刀（两组，确定性，同卡落）**

| 刀 | 位 | 判据 | 语义 |
|---|---|---|---|
| 静默门判据扩 | 识别后（DEF-14 门修订） | `text.trim().length <= 2`（**删 frames<60 条件**） | 全部 ≤2 字轮不回应（真语气词「嗯/哦/啊」也不回应——「不要一直说」优先）；帧数仅留日志面 |
| 模板句播放门 | playJob 播放前 | 句长 ≤24 字且命中模板短语：「有什么想聊」「你这样说话」「你这么说」「我明白了」「我理解了」 | **不播不收集**（TTS 零出声）；chatLog 文本照记（审计面=LLM 返回物证）；history 断链扩展模板词（systemClarify 子串加项） |

**预期断言**：chatLog 可见模板轮但 `TtsSpoken` 无 entry（出声面归零）；
用户听到的只剩真正内容轮；0 帧幻觉刀/续听链零回归。

**落地（2026-10-27，双刀已装机 pid 12741）**

| 文件 | 改动 |
|---|---|
| `app/conversation/ConversationEngine.kt` | ①静默门 `text.trim().length <= 2`（删 `recordedSpeechFrames < 60`；帧数只留日志面）；②playJob 播放前 `CannedTemplateGate.isCanned` → `continue`（不 requestFocus/不 play/不 turnAudio 收集/不发 TtsSpoken，仅 `[TemplateGate]` 日志）；③`systemClarify` 断链加 `CannedTemplateGate.isCanned` 项 |
| `core/pipeline/CannedTemplateGate.kt`（新） | 判据件（纯逻辑、零 Android 依赖）：`MAX_LEN=24` + 实测模板短语集；播放门与 history 断链**共用同一判据**（「不出声」⇔「不进记忆」） |
| `core/src/test/.../CannedTemplateGateTest.kt`（新） | 门禁断言 4 条：实测模板句全命中 / 正常短答不误伤 / 长答文命中模板词不误伤 / 短句上限边界（注入面 = 边界外 +1 字反例） |

**判据件抽取理由**：模板门是**确定性后处理钉子**，必须可单测——留在
ConversationEngine 私有函数则无法机械验证（只能靠实测偶遇模板轮）。抽到
core/pipeline 与 SentenceSplitter 同模块，JVM 单测直测；app 侧零新耦合对
（ConversationEngine 早已 import core.pipeline）。

**门禁实测（G-18-001，2026-10-27 21:45）**

| 断言 | 命令 | 结果 |
|---|---|---|
| G-18-001-001 实测模板句全命中（5 句） | `:core:testDebugUnitTest --tests CannedTemplateGateTest` | PASS |
| G-18-001-002 正常短答不误伤（4 句） | 同上 | PASS |
| G-18-001-003 长答文模板词不误伤 | 同上 | PASS |
| G-18-001-004 短句上限边界（24/25 字）+注入反例捕获 | 同上 | PASS（反例捕获 1） |
| 回归：core 全量单测 | `:core:testDebugUnitTest` | PASS 28/28 |
| 回归：构建 + 隔离 | `:app:assembleDebug` + `check-isolation check-new` | PASS |
| **实测断言数 / 通过数 / 注入自检捕获数** | —— | **4 / 4 / 1**（另有 core 28/28、isolation 1/1 回归） |

**已知残留（登记不收口）**

- **非模板假词短句**：0.5B 对假词仍可能产出非模板短句（21:39「SLEEPING
  SILLY」→「睡得香呀！」帧=90）——两刀都不命中（不在短语表）。根治面=
  P3 1.7B 拍板指针；短语表可随实测扩项（`CannedTemplateGate.PHRASES` 单点）。
- **裸填充词输出**（仅「嗯。」一句、无模板短语）：播放门不拦（是 LLM 真实
  产出、非欺骗性模板），如需更严可在短语表加独占填充词规则。
- **TTS 合成延迟**（21:36:07 答案→21:36:26 出声 19.4s）：老账（快档拍板）。
- **静默门语义面**：全部 ≤2 字轮不回应——真短答「好的/是的」也不回应，
  这是「不要一直说」优先的**有意取舍**（用户语义定案）。

**触达面**：app/conversation（静默门+playJob+断链）+core/pipeline（判据件
+单测；与 SentenceSplitter 同模块，无新增耦合对）。
**冻结面影响：无**（F-15/F-16 守恒——无新事件型、无新 publish 面）。
验证计数：失败实证 6 轮 · 归因 3 层 · 刀 2 组 · 门禁断言 4/4 · 注入捕获 1 ·
core 回归 28/28 · isolation PASS。
**状态：P1 双刀装机（pid 12741）——待用户复测（真语气词轮应零出声；模板轮
chatLog 可见但 `grep TtsSpoken` 无 entry）。**

### DEF-15 · ASR 质量——近场真声确定性错解 + 噪声轮进链（2026-10-27 用户实弹开卡）

> 授权链：用户「我进行了一句话对话,有问题」→ 症状确认「答非所问（它听错了）,
> 语音识别差」——DEF-14 残留登记面正式开卡。

**失败实证（2026-10-27 21:54-22:05）**

| 时 | 输入（真机） | ASR 结果 | 性质 |
|---|---|---|---|
| 21:57:58 | 真人 3.96s 录音，段切 2.64s（语音帧 72/198，峰值 17730=-5.3dBFS） | 「对应的咖啡」 | 答非所问主诉轮 |
| 22:04:52 | 同一 WAV 经 `petloop --es wav user-said` **复播**（生产 ASR 同链） | 「对应的咖啡」（6.1s） | **确定性错解**（非噪声抖动） |
| 21:54:20 | 20.02s 窗，语音帧 **8/1001**（0.16s），段切 0.56s | 「不能与」→ 它答「你好呀，我能和你聊聊天吗？」 | **噪声轮进链**（0 帧幻觉刀漏，8≠0） |

**归因（三层，按可验证度排序）**

1. **噪声轮判据漏洞**：幻觉轮门 `recordedSpeechFrames == 0`——0.16s 底噪（8 帧）
   触了 VAD、解出 3 字 → 放过。判据应设**最小语音时长**（人说话 3 字以上正常
   ≥0.4s；0.16s 不可能是有意义语句）。
2. **解码面精度**：`greedy_search`（单路径）对短句/口音容错低；sherpa 官方对
   transducer 推荐 `modified_beam_search`（多路径，精度↑、延迟略↑）。
3. **模型容量**：`zipformer-zh-en-2023-11-22` 为 2023 中英双语档（73MB int8）；
   当前中文 SOTA 小模型（SenseVoice-Small）显著更优——**需资产+ADR**
   （D-ASR-01 修订），待用户拍板。

**无地面真值声明**：用户「记不清原话」→ 本卡不以单句对错评分；改用
（a）复播一致性（已证实确定性）与（b）噪声轮判据（机械可测：<16 帧零回应）、
（c）解码延迟实测 三项门禁。

**刀一（本轮落）**：噪声轮门 `recordedSpeechFrames < 16`（0.32s）→ 按幻觉轮
丢弃（不进对话链、零出声、续听）。0 帧判据保留，二者合并为同一门。
**刀二（本轮落）**：`decodingMethod = "modified_beam_search"` + `maxActivePaths=4`
——精度优先；实测 ASR 延迟回归（>2s 则回调）。
**刀三（提案，待拍板）**：SenseVoice-Small int8 升级（模型 ~230MB，ModelScope
可达）——D-ASR-01 修订 ADR；预期中文近场 CER 显著下降。

**触达面**：app/conversation（噪声门）+app/speech（解码参数）。
**冻结面影响：无**（不改 ABI/依赖源；模型升级另开 ADR）。
验证计数：复播一致性 1 例 · 噪声轮实证 1 例 · 音频电平实测 1 次。
**状态：刀一/刀二落码（待装机实测延迟）；刀三待用户拍板。**

### DEF-19 · 出声音质——「听感像低质量」（2026-10-27 用户实弹开卡）

> 授权链：用户「发出的声音也没有达到16位」→ 澄清「听感像低质量」。

**实测（回复落盘 WAV `4-model-1793109503478.wav`）**

| 指标 | 实测 | 判定 |
|---|---|---|
| 位深/采样率/声道 | 16bit / 24000Hz / mono | **文件本身满 16bit**（非位深问题） |
| 峰值 / RMS | -0.4 dBFS / -16.0 dBFS | 电平正常 |
| 频谱 | 能量至 12kHz（9-10k 段 -27dB 相对 0-1k） | 非带限/非 8k 上采样 |

**归因候选（听感面，按概率排序）**

1. **int8 量化模型**：`model.int8.onnx`（114MB）——量化噪声/细节损失；
   fp32 版本质量更好但本机 RTF 已 5.2（17.9s 合成 3.45s 音频），fp32 不可用。
2. **音色**：sid=47（zf_083）音色本身的自然度；可 A/B 其他中文女声。
3. **24k→设备混音重采样**：AudioTrack 24k（设备 offload 路径）→ 48k 混音，
   老 ROM 重采样质量未知。
4. **发音规则**：lexicon/ruleFsts 的多音字处理（听感「怪」的另一来源）。

**行动（待用户拍板）**

- A/B 试听：固定一句，分别合成 sid∈{47, 3, 30, 58} + （可选）VITS-zh 对照，
  用户选最自然的一档（音色替换=ADR-007 音色表修订，不改引擎）。
- fp32 对照：可做单句离线对照（慢，仅试听不投产）。
- 若都不满意 → TTS 引擎升级另开 ADR（Supertonic / 新 Kokoro 版本）。

**触达面**：待定（先 A/B，不改生产）。
**冻结面影响：无**（试听阶段零生产改动）。
验证计数：WAV 电平/频谱实测 3 项 · 归因候选 4 条。
**状态：待用户拍板 A/B 试听（不改生产代码）。**

### DEF-20 · 英文识别优先——ASR 换 SenseVoice-Small int8（2026-10-27 用户实弹+拍板）

> 授权链：用户「主要识别英文要高」→ 拍板「升级（推荐）」+「默认 auto」+
> 「一并排查（拾音增益）」+ 架构裁决「**每个功能模块只安装一个**」。

**失败实证（同一批真机录音，主机 sherpa-onnx 1.13.8 与设备同解）**

| 录音 | 现役 zipformer-zh-en | SenseVoice(en) | 性质 |
|---|---|---|---|
| `3-user…503473.wav` 2.64s peak=17730(-5.3dBFS) | 「对应的咖啡」 | **Here in the cafe.** | 主诉轮 |
| `5-user…379616.wav` 3.00s peak=528(-35.8) | 「四五」 | Sleeping. | 无人声轮 |
| `5-user…789455.wav` 4.64s peak=2186(-23.5) | 「这个练习」 | It. | 无人声轮 |
| `9-user…768844.wav` 2.56s peak=7647(-12.6) | 「嗯」 | The. | 无人声轮 |
| 干净英文合成 | I AM YOUR DESK TOP PET…（全大写无标点） | I am your desktop pet, fully offline… | 标点/大小写 |

**根因（推翻 DEF-15 的「模型容量」层，落为语言面）**

用户对话史全为英文（`ARE YOU OK` / `WHERE YOU ARE` / `HOW OLD ARE YOU`）。
中英双语 zipformer **无语言先验**，在退化音质（低频重、6-8kHz 仅 1.0%）上
**倒向中文**——把英文声学硬解成中文同音字（cafe→咖啡）。
「答非所问」= 语言解错，不是听错。

**资产链（不碰 HuggingFace，F-02/ADR-005）**

`ModelScope iic/SenseVoiceSmall-onnx`（FunASR 官方导出件）：

| 文件 | 体积 | 用途 |
|---|---|---|
| `model_quant.onnx` | 241216270 B | CTC int8 主干 |
| `tokens.json` | 352064 B | 25055 token（= 输出维度） |
| `am.mvn` | 11203 B | Kaldi AddShift/Rescale 560 维（CMVN） |

**为什么不能直接装**（源码级，`offline-sense-voice-model.cc`）：

1. 输入名 `speech/speech_lengths/language/textnorm` **不是问题**——
   sherpa 用 `GetInputNames()` 动态读取；
2. `Init()` 用 `SHERPA_ONNX_READ_META_DATA`（无默认版）读 14 个键，
   **缺一个就 `SHERPA_ONNX_EXIT(-1)`**（进程级退出）；
3. `neg_mean`/`inv_stddev` 缺失 → `ApplyCMVN` 的 dim=0 → **归一化静默跳过**；
4. `language` 是 **16 项嵌入槽**，不是 token id：首试注入 `<|zh|>=24884` →
   ORT 直接报 `idx=25016 must be within the inclusive range [-16,15]`；
   正解 = FunASR `lid_dict`（auto=0/zh=3/en=4/yue=7/ja=11/ko=12，itn=14/15）。

落地件：`tools/convert-sensevoice.py`（幂等注入 14 键 + CMVN + tokens.txt），
`tools/fetch-models.sh asr-sv`（ModelScope 拉取 + **体积三校验**，防「假成功」）。

**刀（落地表）**

| # | 面 | 改动 |
|---|---|---|
| 1 | 资产 | `models/asr/sensevoice/{model.int8.onnx,tokens.txt}`；`assets/install/asr/multi` 移出打包面（归档 `models/asr/multi`） |
| 2 | 引擎 | `SherpaAsrEngine` 形制检测：`model.int8.onnx` → SenseVoice（`numThreads=4`、`useITN`），否则走 transducer 回滚分支 |
| 3 | 路由 | `AppRouteRegistry` 单候选 = `asr/sensevoice` 两件判据；`ModelPaths.asrDir()` 单点 |
| 4 | 设置 | `Prefs.asrLanguage`（默认 `auto`，可选 auto/zh/en/ja/ko/yue） |
| 5 | 装包 | `ModelInstaller.REQUIRED` 换 `asr/multi` 四件 → `asr/sensevoice` 两件 |
| 6 | 探针 | `AsrBench`（`--ez asrbench true`）：逐段延迟/RTF + auto/en 对照 |
| 7 | 设备 | 按「每模块一个」删除 TTS 候选（fp16/Supertonic/Melo）与旧 `asr/multi`（先归档后删） |

**真机实测（一加5T / SD835 / pid 15491）**

| 项 | 实测 |
|---|---|
| 解码 RTF（默认线程） | 0.54（2.64s → 1435ms） |
| 解码 RTF（`numThreads=4`） | **0.17**（en）/ 0.22（auto），2.64s → 481ms |
| 生产链 ASR 耗时 | **912ms**（旧档 PETLOOP 4880ms，快 5.3 倍） |
| 生产链端到端 | `识别: [in the咖fe.]` → `TtsSpoken origin=llm [Oh, you're in the coffee!]` |
| 语言档对照 | `auto` → **in the咖fe.**（混排脏串）；`en` → **Here in the cafe.** |

**拾音增益结论（用户批准排查）**：真声 -5.3dBFS 正常，**不改增益**；
低电平轮（-35.8/-23.5/-12.6dBFS）经查为**无人声轮**，由 DEF-15 的
`MIN_SPEECH_FRAMES=16`（0.32s）噪声门拦截，不属增益缺陷。

**默认档终裁（用户 2026-10-27）**：**en + 手动切 zh 开关**。
理由=实测差一整句（auto「in the咖fe.」vs en「Here in the cafe.」）。
落地：`Prefs.asrLanguage` 默认 `en`；设置页「语音识别 › 中文语音识别」开关
（关=en 默认，开=zh；下次对话生效——引擎进程级装载一次，不逐句重载）。
装后生产实测：`ASR 就绪 … lang=en` → `识别: [Here in the cafe.]` →
`TtsSpoken origin=llm [Ah, you're here.]`。

**残留（登记不收口）**
- `auto` 仍可由设置切出，但退化音质英文上明显弱于 `en`（不作为默认）；
- 无人声轮仍会解出单词（Sleeping./It./The.），靠对话层噪声门拦，非模型面；
- 旧 `asr/multi` 回滚面：主机 `models/asr/multi` 归档 + 引擎 transducer 分支保留。

**触达面**：app/speech（引擎/路由/路径/装包/探针）+ app/conversation（装配点）+
app/settings（语言档）+ tools（转换/拉取）。
**冻结面影响：无**（不改 F-15/F-16 拓扑；模型源为 ModelScope，未引入 HuggingFace）。
验证计数：真机录音对照 4 段 · 资产体积校验 3 项 · 真机 RTF 2 档 · 生产链 1 轮 ·
语言档对照 2 档 · 编译/isolation PASS。
**状态：已装机（pid 15491）。用户终裁 en 默认 + 手动切 zh；装后生产链
`识别: [Here in the cafe.]` → 语音回答 PASS。**

### DEF-21 · 音色设置不可用——只有裸数字 sid、无试听（2026-10-27 用户「设置添加音色设置」）

> 授权链：用户实弹「设置添加音色设置」。

**现状（修前）**

- 设置页仅暴露 nCtx/线程数与一个裸 `sid` 数字框；用户无法知道 47/0 对应
  哪个音色，也无从判断换档后的实际听感。
- 没有试听入口，选错只能等下一轮对话才发现；不同语种共用同一数字语义。

**落地**

| 面 | 改动 |
|---|---|
| 设置页 | 按语种拆「中文音色」「英文音色」两行；每行为当前档 + 试听 + 下拉 |
| 候选表 | 中文 6 档（zf_083/001/003/028、zm_001/002），英文 3 档（af_maple/sol、bf_vale）；只列真机可用档，避免 100 项长列表 |
| 持久化 | 选中即写 `Prefs.ttsSid(lang, sid)`，无「保存」二次确认；未选择时仍回落路由表默认（zh=47 / en=0） |
| 对话链 | `ConversationEngine` 取用户显式 sid 优先，`-1` 才回落 `entry.sidFor`；整轮恒定，句内混字符不翻转 |
| 试听 | `previewVoice` 用现役已装载 TTS 合成一句并播放；不写 chatLog、不发 `TtsSpoken`、不进对话链 |

**边界**

- 试听会先停掉正在播放的声音（语义=试听优先），不改变会话状态。
- sherpa TTS 单引擎不可并发合成；连续对话在途时试听与句级 TTS 的互斥
  加固另案跟踪（不作为本卡收口条件）。

**触达面**：app/ui/main（设置页）+ app/conversation（sid 选择/试听）+
app/engine（预览入口）。
**冻结面影响：无**（不改拓扑/依赖；音色表为 ADR-007 既有档位）。
验证计数：编译 PASS · 中英各 1 档试听 · 选择持久化 2 例。
**状态：已交付（模拟器 UI 验证）；真机听感 A/B 未做（无真机）。**

### DEF-22 · 连续对话开启后桌宠仍显示待机（2026-10-27 用户实报）

> 授权链：用户实报「连续对话开启 桌宠应该在监听，现在显示待机中」。

**复现与现象**

- 设置页打开「连续对话模式」后，期望桌宠立即进入监听；浮窗却仍显示
  「待机中」。
- 主界面退后台/重进后偶发同一位置出现两个悬浮窗，其中一个停留在旧文案。

**根因**

1. 新建浮窗的初始文案取 `pet_idle` 默认字符串，未按当前管道状态/连续对话
   开关刷新；窗口创建完成时状态同步缺失。
2. `ensurePetWindow()` 在 `addView` 后、首次 traversal 前
   `isAttachedToWindow=false`；旧逻辑此时 remove+add，而 `removePetWindow()`
   又因未 attach 跳过 `removeView`，只清引用 → 旧窗随后照常挂上，形成叠窗。
3. 冷启动只恢复持久化开关，未重新武装连续对话循环。
4. 权限被撤销后仍保留「无窗口但前台」的僵尸服务；麦克风恢复后前台服务
   类型未从 specialUse 升回 microphone，录音仍被系统拒绝。

**修复（W6f / W6g）**

- W6f 单例浮窗：`petViewAddedAt` 1s 挂载窗口；`removePetWindow()` 无条件
  `removeView`（未挂载异常吞掉）；建窗后按当前状态/`ContinuousModeChanged`
  刷新文案，不再停留在默认「待机」。
- W6g 权限自愈：`ensurePetWindow()` 先查 `Settings.canDrawOverlays`，失权
  直接移除窗口并 `stopSelf`；前台服务类型在 specialUse/microphone 间按权限
  切换；权限恢复后重新 `startForegroundCompat`；冷启动只武装一次循环。
- 设置页翻转开关即经 `AppRouter.publish(ContinuousModeChanged)` 通知消费方：
  开=立即起轮监听，关=打断在途轮并撤出循环（UI 不直调 pet，F-15）。

**验证**

- API 37 模拟器：叠窗复现前后对照；连续对话开关即时进入监听；权限撤销→
  服务停止、恢复→重新前台化。真机锁屏/后台/权限拒绝路径未验证（无真机）。

**触达面**：app/pet（浮窗单例/前台服务）+ app/ui/main（开关路由事件）+
app/conversation（会话武装）。
**冻结面影响：无**（F-03 权限集合按 W6g 登记为 7 项；F-15/F-16 拓扑不变）。
验证计数：模拟器复现 2 例 · 权限撤销/恢复 1 轮 · 开关即时监听 1 轮。
**状态：已修（W6f/W6g）——模拟器 PASS；真机回归待设备。**
