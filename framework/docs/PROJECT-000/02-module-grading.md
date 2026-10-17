# 模块分级与耦合约束

> 分级决定：模块可以依赖谁、谁可以依赖它、以及模块内部允许多脏。

---

## 1. 分级定义

| 级别 | 含义 | 变更审批 |
|---|---|---|
| **L0 冻结** | 架构语义与引擎选择 | ADR + 三签 |
| **L1 契约** | 跨模块接口（Kotlin 接口 / JNI ABI） | ADR + 双签 |
| **L2 内部** | 模块内部实现 | 任务卡内自由 |
| **L3 表象** | UI、动画、文案、主题 | 自由 |

## 2. 模块清单

| 模块 | 级别 | 职责 | 允许依赖 | **禁止**依赖 |
|---|---|---|---|---|
| `app` | L2/L3 | Compose UI、PetService、权限链、引擎装配 | `core`、`llamacpp`、sherpa AAR | — |
| `app.pet` | L2 | 悬浮窗渲染、状态展示 | `core.pipeline`（只读 PetState） | 直接调 `AsrEngine` / `LlamaBridge` |
| `core` | L1 | 管道编排、引擎接口、模型仓描述 | 仅 AndroidX / coroutines | `app`、`llamacpp`、`third_party` |
| `llamacpp` | L1 | JNI 门面 + 原生库构建 | `third_party/llama.cpp` | `app`、`core` |
| `third_party` | L0 | vendored 源码 | — | 任何反向依赖 |

## 3. 耦合红线（门禁 G-00-001 静态扫描）

```
✗ core  →  app / llamacpp / third_party
✗ app.pet → llamacpp（直接）
✗ 任何 Kotlin 文件 → org.jetbrains... 之外的 llama/ggml 头文件引用
✗ core.speech 实现类被 app 直接实例化（必须经 VoicePipeline）
```

> 说明：`llamacpp` 与 `core` 的隔离是刻意的。`core` 通过 `LlmPort` 接口拿到 LLM，
> 由 `app` 负责把 `LlamaBridge` 适配成 `LlmPort`。这样 core 可以独立做 JVM 单元测试。

## 4. 线程分级（呼应 ADR-002 / F-04）

| 线程 | 拥有者 | 允许的阻塞时长 | 门禁 |
|---|---|---|---|
| Main / UI | Compose | 禁止任何 JNI | G-01-003 |
| `llamaThread` | `llamacpp` | 无上限（长任务） | G-01-003 |
| `asrThread` | VOICE | ≤ 录音片段时长 | G-03 |
| `ttsThread` | VOICE | ≤ 合成句时长 | G-03 |
| `petMain`（Service 主线程） | `app.pet` | 仅窗口操作 | G-02 |

## 5. 禁止的耦合「快捷方式」

| 快捷方式 | 后果 |
|---|---|
| 在 `app` 里直接 `System.loadLibrary` | 绕过 `llamacpp` 的 ABI 契约 |
| 让 `core` 持有 `Context` | 单元测试需 Robolectric，丧失纯 JVM 可测性 |
| 在 JNI 里回调 UI 线程 | 违反 F-04，ANR |
| `AsrEngine` 直接返回 `sherpa.onnx.OfflineRecognizer` | 泄漏第三方类型到契约面 |

## 6. 关联

`01-framework-boundary.md`（冻结面）、`03-speech-pipeline.md`（管道编排）