# 风险登记册与门禁

---

## 1. 风险登记册

| ID | 风险 | 等级 | 状态 | 缓解 | 门禁 |
|---|---|---|---|---|---|
| **R-01** | 神经语音模型源不可达 | ~~高~~ → **已解除** | CLOSED | 实测 ModelScope 镜像 `csukuangfj`/`k2-fsa` 全套 sherpa 模型；GitHub Releases 直连可用 | G-00-005 |
| **R-02** | HuggingFace 全通道不可达 | 高 | MITIGATED | 构建期完全排除 HF；端侧保留为可选源 | G-00-005 |
| **R-03** | KleidiAI 从 github.com 拉取失败 | ~~高~~ → **已解除** | CLOSED | 预置 `third_party/kleidiai` + `FETCHCONTENT_SOURCE_DIR_*`，MD5 已校验 | G-00-002 |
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

### G-01 推理内核（PROJECT-001）

| 编号 | 断言 | 状态 |
|---|---|---|
| G-01-001 | 加载 GGUF 后 prefill 成功 | **NOT_RUN**（待模拟器） |
| G-01-002 | 生成 10 token，回调非空 | **NOT_RUN** |
| G-01-003 | 主线程调用 JNI 抛异常 | **NOT_RUN** |
| G-01-004 | unload → load 可重复 | **NOT_RUN** |

### G-02 桌面宠物（PROJECT-002）

| 编号 | 断言 | 状态 |
|---|---|---|
| G-02-001 | 悬浮窗 ≤2s 出现 | **NOT_RUN** |
| G-02-002 | Home 后仍存在 | **NOT_RUN** |
| G-02-003 | SAW 顺序注入自检 | **NOT_RUN** |
| G-02-004 | 5 状态渲染 | **NOT_RUN** |
| G-02-005 | 停止后清理 | **NOT_RUN** |

### G-03 / G-04 / G-05

见 `04-task-cards.md` 各卡表。**全部 NOT_RUN**。

## 3. 当前实测汇总

| 项 | 数值 |
|---|---|
| 已定义门禁 | 6 (G-00) + 4 (G-01) + 5 (G-02) + 7 (G-03) + 5 (G-04) + 5 (G-05) = **32** |
| 已执行 | 6 |
| PASS | 6 |
| FAIL | 0 |
| NOT_RUN | 26 |
| 注入自检捕获 | 0 |

> 注：G-00-004/005 的扫描范围包含实现代码；随着后续任务引入 sherpa 实现需**每次交付重新执行**，
> 否则可能引入违规引用而无人察觉。

## 4. 冻结面影响

本阶段未修改任何既有冻结面（新建项目）。

## 5. 关联

`04-task-cards.md`、`framework/freeze/FROZEN-baseline.yaml`