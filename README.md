# naoacrtoc — Android 桌面宠物（llama.cpp 离线多语语音对话）

完全离线的桌面宠物：麦克风输入 → 小模型推理 → 语音输出，支持中英多语种。
**不使用系统 TTS / 系统 ASR**（冻结约束 F-02），语音能力全部由随应用分发的神经模型提供。

---

## 快速开始

```bash
# 1. 环境准备（免 sudo）：SDK 组件 + vendored llama.cpp
bash tools/bootstrap.sh

# 2. 拉取模型与运行时资产
bash tools/fetch-models.sh all

# 3. 构建
bash tools/gradlew.sh :app:assembleDebug

# 4. 校验（含冻结约束静态扫描）
bash tools/verify-models.sh
```

## 架构

```
Activity(Compose) ──状态──▶ PetService(FGS microphone)
                               ├── 悬浮窗 (TYPE_APPLICATION_OVERLAY)
                               └── VoicePipeline
                                    ├── AsrEngine  ── sherpa-onnx AAR
                                    ├── LlmPort    ── llama.cpp JNI
                                    └── TtsEngine  ── sherpa-onnx AAR
```

模块：`app`（UI/宠物）、`core`（纯逻辑）、`llamacpp`（JNI）。
依赖方向单向：`app → core`、`app → llamacpp`、`llamacpp → third_party`。

## 技术栈

| 项 | 取值 |
|---|---|
| Gradle / AGP / JDK | 9.6.0 / 9.4.1 / 26 |
| compileSdk / targetSdk / minSdk | 36 / 36 / 26 |
| NDK / CMake | 29.x / 3.31.6 |
| LLM | llama.cpp b11681（vendored，KleidiAI 仅 arm64；ADR-014） |
| 语音 | sherpa-onnx 1.13.8 官方 AAR |
| ABI | arm64-v8a, x86_64 |

## 模型

| 用途 | 模型 | 体积 |
|---|---|---|
| LLM | Qwen2.5-0.5B-Instruct Q4_K_M | 469MB |
| ASR | zipformer-ctc-small-zh int8 | 59MB |
| TTS | Kokoro-82M multi-lang v1_0 | 333MB |

详见 `models/README.md`。

## 治理

本项目沿用 DisSleepyCat 的治理体例：

- `AGENTS.md` — 强制总纲（冻结面规则、门禁语法、命令白名单）
- `.opencode/agent/*.md` — 7 个角色专项指令
- `framework/docs/adr/` — 架构决策记录（ARCH + SEC 双签）
- `framework/freeze/` — 冻结面定义 F-01 ~ F-08
- `framework/docs/PROJECT-000/` — 架构基线、任务卡、风险与门禁
- `framework/STATUS.yaml` — 全局进度

**任何参与本项目的 Agent 开工前必须先读 `AGENTS.md`。**

## 许可

代码 MIT。模型各自遵循其原始许可证（Apache-2.0 / MIT），详见
`framework/docs/PROJECT-000/05-risk-and-gates.md` 供应链登记表。