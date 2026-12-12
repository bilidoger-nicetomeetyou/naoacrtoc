# 仓库结构

```
naoacrtoc/
├── AGENTS.md                       # 强制总纲（Agent 必读）
├── settings.gradle.kts             # 3 个模块 + flatDir 本地 AAR
├── build.gradle.kts                # 仅声明插件，不 apply
├── gradle/libs.versions.toml       # 版本目录（单一事实源）
├── gradle.properties
├── local.properties                # 不入库（sdk.dir）
│
├── app/                            # L2/L3 应用模块
│   ├── build.gradle.kts
│   └── src/main/
│       ├── AndroidManifest.xml     # F-03 权限集合（8 项 allowlist；INTERNET 仅模型下载）
│       ├── java/com/naoacrtoc/app/
│       │   ├── MainActivity.kt     # 权限引导 + 启动入口
│       │   ├── PetApp.kt
│       │   └── pet/
│       │       ├── PetService.kt   # FGS + 悬浮窗（F-01）
│       │       └── PetWindowParams.kt
│       └── res/                    # 主题、字符串、图标、气泡背景
│
├── core/                           # L1 纯逻辑模块（可 JVM 单测）
│   └── src/main/java/com/naoacrtoc/core/
│       ├── pipeline/Pipeline.kt    # PetState / PipelineEvent / 端口接口
│       ├── speech/SpeechEngines.kt # AsrEngine / TtsEngine / VadDetector
│       └── util/AppLog.kt          # 隐私受限日志
│
├── llamacpp/                       # L1 JNI 模块
│   ├── build.gradle.kts            # NDK29 / CMake 3.31.6 / KleidiAI 预置
│   ├── consumer-rules.pro          # 保留 JNI 方法
│   └── src/main/
│       ├── cpp/CMakeLists.txt
│       ├── cpp/llamacpp_jni.cpp    # 加载/预填/生成/token 回调
│       └── java/com/naoacrtoc/llamacpp/LlamaBridge.kt
│
├── third_party/                    # 不入库
│   ├── llama.cpp/                  # tag b11681（ADR-014 升级；bootstrap.sh 拉取）
│   ├── kleidiai/                   # v1.31.0，MD5 930495f...
│   └── sherpa/sherpa-onnx-*.aar    # 1.13.8 官方 AAR
│
├── models/                         # 不入库（fetch-models.sh 拉取）
│   ├── llm/  asr/  tts/
│
├── tools/                          # 免 sudo 工具链
│   ├── bootstrap.sh                # SDK 组件 + vendored 源码
│   ├── fetch-models.sh             # 多源分层拉取
│   ├── fetch-inject.sh             # r9 探针激励产链（Kokoro sid=47 生成/校验/push/备份/替换/回滚）
│   ├── fetch.sh                    # 并发 + 续传下载器
│   ├── fetch-retry.sh              # 退避重试包装
│   ├── gradlew.sh                  # 本地 gradle 引导
│   └── verify-models.sh            # 模型完整性校验
│
├── framework/                      # 治理层
│   ├── STATUS.yaml                 # 全局进度
│   ├── freeze/                     # 冻结面定义
│   │   └── FROZEN-baseline.yaml
│   └── docs/
│       ├── adr/                    # ADR-001..009
│       └── PROJECT-000/            # 架构基线
│           ├── README.md
│           ├── 01-framework-boundary.md
│           ├── 02-module-grading.md
│           ├── 03-speech-pipeline.md
│           ├── 04-task-cards.md
│           ├── 05-risk-and-gates.md
│           └── 06-repo-layout.md
│
└── .opencode/agent/                # 角色专项指令
    ├── ARCH.md  BUILD.md  LLM.md
    ├── VOICE.md PET.md  SEC.md  QA.md
```

## 变更来源约定

| 目录 | 来源 | 校验 |
|---|---|---|
| `third_party/llama.cpp` | `tools/bootstrap.sh`（gitcode 优先） | tag == `b11681` |
| `third_party/kleidiai` | `tools/bootstrap.sh`（gh-proxy） | 版本 == `1.31.0`；MD5 == `930495f3aeb16b25dc18a2bde45924f4` |
| `third_party/sherpa` | `tools/fetch-models.sh runtime` | 版本 == `1.13.8` |
| `models/**` | `tools/fetch-models.sh` | `.done` 标记 + SHA-256 |
| `inject/**`（设备侧 `<internal>/files/models/inject/`） | `tools/fetch-inject.sh`（r9 起） | 装机实例 sha256 自证；canonical sha 见下「探针激励登记块」 |

**禁止手工修改上述任何目录**（AGENTS.md §4 禁止事项 #2）。

## ASR 档位登记块（D-ASR-01，2026-10-22）

| 项 | 取值 | 依据 |
|---|---|---|
| ASR 语档 | **中英双语唯一档** `asr/multi`（zipformer-zh-en transducer） | D-ASR-01；`SherpaAsrEngine` ENGINE_ID=`sherpa-zipformer-zh-en-trans`，supportedLanguages 恒 `[zh,en]` |
| 装包清单 | 4 件：`encoder.int8.onnx` / `decoder.onnx` / `joiner.int8.onnx` / `tokens.txt`（`asr/multi` 由 OPTIONAL **升 REQUIRED**） | `ModelInstaller.kt`；bbpe.model 仅训练期用，不入清单（assets 仍在，不解压） |
| zh 主档退役 | `asr/zh`（zipformer-ctc-zh int8 单文件 3 件，62.9MB）**物理删除** + 全部代码分支删除（形制 A/回落/设置位） | commit `fc5b1a7`（码面 11 files +48/−112）、`4264aec`（工具链） |
| APK 减重 | **−62.9MB**（包内 `assets/install/asr/` = multi 5 件唯一档，unzip 实测 zh 零件） | assembleDebug 后 `unzip -l` 核验 |
| 删除前备份 | `/tmp/opencode/backup-asr-zh/`：`model.int8.onnx` sha `32e5f17cc9a77d…` · `tokens.txt` `6fed8c6c24…` · `bbpe.model` `503204e0…`（双端一致 ✓，恢复源在手） | 2026-10-22 22:36 校验 |
| 设备侧清理 | `files/models/asr/zh` 已 `run-as rm`；恢复源 = 上述 PC 备份 | 2026-10-22 22:45 |
| 激励复置事件 | 装机复证轮发现 canonical `loop.wav` 被灭（PetLoop 自举体 72,008B VITS 重建覆盖；灭因排查 installer 无删除语义已排除，未定），经 `fetch-inject.sh` backup→push→swap 复置 canonical `f37f8b217bfc97…`（51,114B）✓ | 22:45–22:48；备援=`loop.wav.bak`（=自举体，可再生瞬态） |

## 探针激励登记块（r9，2026-10-22）

设备侧 `files/models/inject/`（ModelPaths root=internal，不入 Git）：

| 文件 | 状态 | 规格 | 来源 |
|---|---|---|---|
| `loop.wav` | **canonical 现役**（petloop 默认激励） | 16kHz mono 16-bit · 51,114B · 25,535 采样（1.596s） | `tools/fetch-inject.sh`（Kokoro `model.int8.onnx` · sid=47 · speed=1.0 · 文本 A1「你好呀小猫」· 峰值归一化 0.95 → 线性重采样 16k） |
| `loop.wav.bak` | **不存在**（r9 实施事故丢失，不伪造） | — | — |
| `loop-next.wav` | canonical 同体副本（双端 sha lockstep 留证） | 同上 | 同上 |
| `probe_zh/mix/en.wav` | r5 时代存量（不在 r9 变更面） | — | 人工放置 |

canonical sha256（装机实例自证，PC 侧重算时长域稳定但**非逐位确定**——ONNX 运行时特性）：
`f37f8b217bfc97e79ae649be34bc416e088242e5ad6b19b4fe1f73270e195f9f`
配方级可重算；逐位以装机实例为准（push/swap 双端 sha lockstep 校验）。
事故与保险降级详见 `framework/docs/PROJECT-QTTS/03-defect-cards.md` r9 事故登记段。

## 引擎与探针登记册（2026-10-21 增量，来源 PROJECT-QTTS 冗余分析）

引擎实现（多形态属 ADR-004 择档体系，非冗余）：

| 实现 | 地位 | 备注 |
|---|---|---|
| `app/speech/SherpaAsrEngine.kt` | **生产** | zh CTC / multi transducer 双形制合一，无 ASR 冗余 |
| `app/speech/SherpaKokoroTtsEngine.kt` | **生产主档** | int8 优先；电话/英文与中英混合默认 |
| `app/speech/SherpaVitsTtsEngine.kt` | **生产回落档** | TTS 降级路径判据兜底 |
| `app/speech/SupertonicTtsEngine.kt` | **评测件 / 待退役** | 仅 `TtsQuality`（ASR 回环 CER 对比）引用；无 OPTIONAL 资产清单。处置候选见 D-QTTS-r3 |
| `app/speech/SileroVad.kt` | 生产主 VAD | |
| `core/speech/EnergyVad.kt` | 生产降级 VAD | 有意双轨 |

探针家族（`BuildConfig.DEBUG` 门控 + R8 死分支剥离，release 代价≈0；约为 speech/ 目录 66% 行数）：

| 探针 | 用途 | 现时目标是否过期 |
|---|---|---|
| `VadProbe` / `VadCal` / `VadTiming` | Silero/Energy 双 VAD 灵敏度与时序调参（支撑 G-04 门禁三轮实测） | **未过期**（当前 Silero 主轨参数仍由其维护） |
| `SpeechSelfTest`（含 25 断言） | 门禁自检总入口 | 未过期；内部 `runLlm` 模型常量脱节 → **D-QTTS-r3** |
| `AcousticLoopback` | 扬声器→麦克风物理回环验证 | 未过期 |
| `TtsBench` / `TtsQuality` / `StreamTtsProbe` | TTS 引擎矩阵 RTF/质量/流式对比（ADR-010 选型证据链） | 评测价值位；Kokoro 接线后进入维护观测期 |
| `PipelineProbe` / `DegenerateProbe` / `SrcTest` | 句切边界/退化文本/音源样式 | 未过期 |
| `InjectedConversation` | 注入式端到端（VAD 无人声环境替代） | **漂移已实证**（硬绑 VITS）→ **D-QTTS-r2** |
| `PetLoop` | 全链门禁（逐环节复用生产类） | 同上漂移 → **D-QTTS-r2** |
| `convtest`（MainActivity 探针） | 生产编排器冒烟 | **双实例内存隐患** → **D-QTTS-r2** |
| `PerfProbe` / `PrefillProbe` / `PrefillThreads` / `QuantBench` / `KvProbe` / `LlmBench` | llama.cpp 参数矩阵证据链（ADR-012/014） | 未过期 |
| `LangProbe` | r7 控制点实证：语言约束落点（方案 b system 尾 / 方案 c user turn 头）对 prefill 与前缀复用的代价，含 zh/en 约束有效性生成组 | 活跃（D-QTTS-r7 控制点，实测数据见 03 卡 r7 段） |
| `MicRecord` | 真实麦克风 WAV 落盘（录音质量基准/回环注入料） | 未过期 |

缺陷卡登记：`PROJECT-QTTS/03-defect-cards.md`（D-QTTS-r1~r4，阶段 0 待 ARCH 签署）。

## 关联

`01-framework-boundary.md`、`tools/README.md`