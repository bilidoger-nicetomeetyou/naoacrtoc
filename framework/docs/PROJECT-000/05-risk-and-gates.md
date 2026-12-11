# 风险登记册与门禁

---

## 1. 风险登记册

| ID | 风险 | 等级 | 状态 | 缓解 | 门禁 |
|---|---|---|---|---|---|
| **R-01** | 神经语音模型源不可达 | ~~高~~ → **已解除** | CLOSED | 实测 ModelScope 镜像 `csukuangfj`/`k2-fsa` 全套 sherpa 模型；GitHub Releases 直连可用 | G-00-005 |
| **R-02** | HuggingFace 全通道不可达 | 高 | MITIGATED | 构建期完全排除 HF；端侧保留为可选源 | G-00-005 |
| **R-03** | KleidiAI 从 github.com 拉取失败 | ~~高~~ → **已解除** | CLOSED | 预置 v1.31.0 + 修正 `FETCHCONTENT_SOURCE_DIR_KLEIDIAI`；MD5 `930495f…` 与 Release 离线构建已验证（2026-12-11） | G-00-002 |
| **R-04** | GitHub Release 限速（~300KB/s） | 中 | MITIGATED | 多路 Range 并发 + 断点续传；gitcode 镜像用于源码 | — |
| **R-05** | 无真机，KleidiAI/性能无法验证 | 中 | OPEN | 功能验证在 x86_64 模拟器；性能结论一律标注「待真机」 | G-00 |
| **R-06** | NDK 版本与 KleidiAI 兼容性 | ~~高~~ → **已解除** | CLOSED | NDK 29.0.14206865 实测编译通过（arm64 含 libkleidiai.so） | G-00-001 |
| **R-07** | Android 15+ SAW→FGS 顺序导致服务起不来 | 高 | OPEN | 顺序写入冻结面 F-01 + 注入自检 | G-02-003 |
| **R-08** | 两套原生运行时体积与共存 | 中 | OPEN | `pickFirsts` 去重 + APK 体积监控 | G-00-003 |
| **R-09** | ASR 语种判定不准 | 中 | OPEN | 语种先判定再路由（ADR-007）；错判时降级为单语种 Profile | G-04-001 |
| **R-10** | 打断时麦克风自触发（扬声器串音） | 中 | OPEN | 播放期间降 VAD 灵敏度；必要时提示用耳机 | — |
| **R-11** | 0.5B 模型长回答质量不足 | 低 | OPEN | 限制 `maxTokens`；句级 TTS 降低感知压力 | — |
| **R-12** | Gradle wrapper 无法从 services.gradle.org 生成 | 低 | RESOLVED | 本地缓存 distribution 手动装配 wrapper（`tools/gradlew.sh`） | — |

## 2. 门禁清单

### G-00 环境与构建（PROJECT-001）

| 编号 | 断言 | 机械验证方式 | 实测 |
|---|---|---|---|
| G-00-001 | 双 ABI 编译产出 | `find llamacpp/build -name libnaoacrtoc_llamacpp.so` 计数 == 2 | **PASS** |
| G-00-002 | KleidiAI 仅 arm64 | `unzip -l apk \| grep libkleidiai.so` 仅 arm64 | **PASS** |
| G-00-003 | 无重复 .so | `unzip -l apk` 内文件名去重无冲突 | **PASS** |
| G-00-004 | 无系统语音引擎 | `grep -rE "TextToSpeech\|SpeechRecognizer" app/ core/` == 0 | **PASS** |
| G-00-005 | 无 HF 依赖 | `grep -r "huggingface.co" tools/ *.kts` == 0 | **PASS** |
| G-00-006 | APK 构建 | `./gradlew :app:assembleDebug` 成功 | **PASS** |
| G-00-007 | 模块隔离触达面（F-15/F-16 第一/第二纪律） | 任务卡「触达模块清单」声明的路径集 ⊇ git diff 触达路径集（越界计数 == 0）；机械扫描器 `tools/check-isolation.sh`（snapshot/check-new/check 三模式；**存量基线 33 对已捕获** `tools/isolation-baseline.txt`；core＝纯叶子层佐证：core/src 仅 1 处 `com.naoacrtoc` import 且属 AppLog 豁免面） | **工具落地 ✅ 自测 5/5 PASS**（自身对照 PASS；注入负例（剪除真实对）FAIL 捕获 exit1；check 正例 PASS／负例越界 exit1／无效 base exit2）——**任务级首检 NOT_RUN**（随下一开卡执行并记入实测） |

### G-01 推理内核（PROJECT-001）

模拟器实测。模型：`qwen2.5-0.5b-instruct-q4_k_m.gguf`（Q4_K_M，462.96 MiB）
> 注（2026-10-22 D-QTTS-r5-d）：该档案已退役删除（`PROJECT-000/07-llm-model-selection.md` §9.2）；
> 现役 = Qwen3-0.6B-Q4_K_M。本节数值为历史实测记录，不作回归门槛。

| 编号 | 断言 | 实测观察 | 结果 |
|---|---|---|---|
| G-01-001 | 加载 GGUF 后 prefill 成功 | `LLM-LOAD OK nCtx=2048`；`prefill OK: 26 tokens` | **PASS** |
| G-01-002 | 生成 token，回调非空 | 24 token / 24 回调 / 2947ms ≈ **8 tok/s**（x86_64 软模拟，无 KleidiAI） | **PASS** |
| G-01-003 | 主线程调用 JNI 被拦截 | 注入自检：主线程 prefill → `IllegalArgumentException: 禁止在主线程 prefill（ADR-002 F-04）` | **PASS** |
| G-01-004 | unload → load 可重复 | `LLM-RELOAD OK` | **PASS** |

> 生成质量抽样：「用一句话介绍你自己」→「我是你最忠实的宠物助手，随时为你提供和信息帮助。」
> **性能数字为模拟器值，不代表真机**（R-05）。

### G-02 桌面宠物（PROJECT-002）

模拟器：`Medium_Phone_API_37.0`（x86_64，API 37）　APK：`app-debug.apk`

| 编号 | 断言 | 实测命令 | 观察 | 结果 |
|---|---|---|---|---|
| G-02-001 | 悬浮窗 ≤2s 出现 | `adb shell am start ... --ez pet_autostart true` | 日志 `悬浮窗已添加 visibility=8`（8=VISIBLE） | **PASS** |
| G-02-002 | Home 后仍存活 | `input keyevent HOME` → `dumpsys window` | `ty=APPLICATION_OVERLAY` 窗口保留；`isForeground=true types=0x00000080` | **PASS** |
| G-02-003 | SAW 顺序注入自检 | — | **NOT_RUN**（需构造缺陷后重跑） | NOT_RUN |
| G-02-004 | 5 状态渲染 | — | 状态机已实现，渲染待接管道 | NOT_RUN |
| G-02-005 | 停止后清理 | `am force-stop` → `dumpsys` | ServiceRecord=0；本包窗口数=0 | **PASS** |
| G-02-006 | FGS 类型正确 | `dumpsys activity services` | `types=0x00000080` = FOREGROUND_SERVICE_TYPE_MICROPHONE | **PASS** |

> G-02-001/002/005/006 的验证入口是 `--ez pet_autostart true`，
> 该入口**仅在 BuildConfig.DEBUG 生效**，release 构建不响应。

### G-03 语音管道（PROJECT-003）

模拟器实测。入口：`adb shell am start -n com.naoacrtoc.app/.MainActivity --ez selftest true`

| 编号 | 断言 | 实测观察 | 结果 |
|---|---|---|---|
| G-03-001 | 中文 ASR 输出正确文本 | zipformer-ctc-zh 加载成功；闭环识别「今天天气很好」→「今天天气很好」CER=0.00 | **PASS** |
| G-03-002 | 中/英各合成 1 条 WAV | VITS：中文 39186 采样@8kHz、英文 1689；Kokoro：中文 91524@24kHz(sid=47)、英文 41614(sid=5)，均非全零 | **PASS** |
| G-03-003 | 无模型时抛异常且无系统回落 | Kokoro 未就绪时抛 `ModelMissingException`，日志无 `TextToSpeech` 调用 | **PASS** |
| G-03-004 | 无标点长句仍能切句 | `SentenceSplitterTest` 10/10 通过（纯 JVM） | **PASS** |
| G-03-006 | TTS 播放采样率正确 | VITS 实测 8000Hz、Kokoro 实测 24000Hz，引擎各自声明 | **PASS** |
| G-03-005 | 连续 5 轮完整往返 | — | NOT_RUN |
| G-03-007 | 三类推理线程物理分离 | — | NOT_RUN |

> **闭环判据说明**：验收用 CER（字符错误率）≤ 0.35，而非逐字精确匹配。
> 理由：小型 CTC 模型在合成音频上会出同音字（「小米」→「找你的」），
> 逐字匹配会把**模型能力边界**误判成**管道故障**。
> 短句可稳定达到 CER=0.00，长句 0.18~0.50 属模型精度范围。

### G-04 / G-05

见 `04-task-cards.md` 各卡表。**全部 NOT_RUN**。

### G-06 真机性能（ADR-010 引入）

设备：一加5T / 骁龙835(MSM8998) / arm64-v8a / 7.9GB / Android 10 (API 29)。
入口：`adb shell am start -n com.naoacrtoc.app/.MainActivity --ez perf true`

| 编号 | 断言 | 实测 | 结果 |
|---|---|---|---|
| G-06-001 | 默认 TTS 真机 RTF < 1.0 | VITS RTF **0.39**（合成 5.14s 音频耗时 1983ms） | **PASS** |
| G-06-002 | nThreads=4 时 LLM ≥ 15 tok/s | **21.36 tok/s**，prefill 914ms | **PASS** |
| G-06-003 | 默认档禁用 Kokoro | Kokoro RTF **7.66** → 判定不可用，已降级为可选档（ADR-010 F-09） | **PASS** |
| G-06-004 | ASR 真机 RTF | **0.15**（5.35s 音频 812ms），文本完全正确 | **PASS** |

> **ADR-019 退役注记（2026-10-23，历史行不改写）**：G-06-001/003 的 VITS 档与
> 「Kokoro 不可用」结论系 ADR-010 时代（fp32 Kokoro / VITS 默认档）实测记录。
> ADR-019 后：TTS 单档化——Kokoro int8 升唯一必备档（r7-r9 实测翻案线为主），
> VITS 打包面退役，G-06-001/003 两断言针对现役链路**不再执行**（办法=Kokoro int8
> 现役 RTF 需以 G-06 组新断言编号补测，待真机重连）；F-09 status=SUPERSEDED_BY_ADR-019。

### G-07 延迟优化（ADR-011 引入）

| 编号 | 断言 | 实测 | 结果 |
|---|---|---|---|
| G-07-001 | 流式合成降低首字延迟 | 阻塞 3592ms → 流式 **1050ms**（降 70%，3.4×） | **PASS** |
| G-07-002 | 句级流水线降低首句等待 | 3 句串行 8393ms → 流水 **1382ms**（降 84%，6×） | **PASS** |
| G-07-003 | 流水线不降低总吞吐 | 串行 8393ms vs 流水全量 3775ms | **PASS** |

### G-08 接线与 prefill 优化（ADR-012 引入）

| 编号 | 断言 | 实测 | 结果 |
|---|---|---|---|
| G-08-001 | 第 2 轮 prefill < 第 1 轮 0.7 倍 | 1294ms → 562ms（0.43×） | **PASS** |
| G-08-002 | 预热后首轮 prefill < 800ms | **520ms** | **PASS** |
| G-08-003 | 端到端首音频延迟 < 4000ms | **3384ms**（前 6930ms） | **PASS** |
| G-08-004 | KV 复用后多轮答案无串味 | 4 轮上下文连贯（人工核对） | **PASS** |

复现命令（全部单条adb，无真人参与）：

```bash
D=d5b395cf
adb -s $D install -r app/build/outputs/apk/debug/app-debug.apk
adb -s $D shell am start -n com.naoacrtoc.app/.MainActivity --ez kvprobe true       # G-08-001/004
adb -s $D shell am start -n com.naoacrtoc.app/.MainActivity --ez convinject true   # G-08-002/003
adb -s $D logcat -d | grep -E "KvProbe|InjectConv|LlamaPort"
```

线程数扫描（LLM）：

| nThreads | prefill | 生成 |
|---|---|---|
| 2 | 1768ms | 13.02 tok/s |
| **4** | 914ms | **21.36 tok/s** |
| 6 | 817ms | 17.69 tok/s |

> **KleidiAI 收益**：真机 21.4 tok/s vs x86_64 模拟器 8 tok/s ≈ **2.7×**，F-05 假设成立。
> **线程存在最优点**：6 线程比 4 线程慢 17%——"多核就用满"是错的（F-10）。

## 3. 当前实测汇总

| 项 | 数值 |
|---|---|
| 已定义门禁 | 33（G-00:6、G-01:4、G-02:6、G-03:7、G-04:5、G-05:5） |
| 已定义门禁 | 38（G-00:7、G-01:4、G-02:6、G-03:7、G-04:5、G-05:5、G-06:4）——ADR-021 增 G-00-007（模块隔离——扫描器已落地＋存量基线 33 对，任务级首检已实测 PASS，见 Q26） |
| 已执行 | 25 |
| PASS | 24 |
| FAIL | 0 |
| NOT_RUN | 13 |
| 注入自检已执行 | 2（G-01-003 主线程守卫、G-00-004/005 静态扫描） |

# ---- 会话 Q26：DEF-5 收口 + 连续语音对话 v1 + 设置页重排（实测留证） ----
# - 门禁实测：G-00-001 尚未在此阶段施工；本批断言执行 3 项：
#   ① G-00-007 check-new：bash tools/check-isolation.sh check-new
#      tools/isolation-baseline.txt → [PASS] 无新增耦合对（x4 构建轮内复跑）
#   ② G-00-007 check（任务级触达面）：diff(HEAD) 源路径 ⊆ 声明集 8 前缀
#      → [PASS]（本批提交链共用声明）
#   ③ 构建级 :app:assembleDebug BUILD SUCCESSFUL（x3：重排 4s / 路由表改线 6s /
#      装机后冷启动 prefill ok=true 17:11:43 进程 7032）
# - NOT_RUN（待用户陪跑，另轮登记）：连续对话端到端回听循环节拍断言、
#   EN 简短约束生成断言、设置页视觉验收
# - 扫描器既有盲区如实登记：全限定名调用不产生 import 行 → 实质直连漏检；本次
#   由人工自查拦获（pet→settings），RouteTable 落法为纪律正解；补扫描面
#   （索引含全限定调用）记入 G-00-007 演进欠账（另卡）；G-00-007 任务级首检
#   已实测（本批提交链 check PASS×4 + check-new PASS），行 152「随下一开卡」
#   表述就此收口。

> **警告**：G-00-004/005 与 G-02-006 的扫描/断言依赖实际代码，
> 后续引入新代码后**必须重跑**全部门禁，否则可能引入违规引用而无人察觉。
> `tools/verify-models.sh` 可一键执行 G-00 组静态扫描。

## 4. 冻结面影响

本阶段未修改任何既有冻结面（新建项目）。

## 5. 关联

`04-task-cards.md`、`framework/freeze/FROZEN-baseline.yaml`