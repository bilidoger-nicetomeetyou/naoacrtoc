# naoacrtoc — Android 桌面宠物（llama.cpp 离线多语语音对话）

[English](README.md) | **简体中文**

完全离线的桌面宠物：麦克风输入 → 小模型推理 → 语音输出，支持中英多语种。
**不使用系统 TTS / 系统 ASR**（冻结约束 F-02），语音能力全部由随应用分发的神经模型提供。

应用内文案默认英文，可通过系统或应用语言设置切换为简体中文；英文文档见
[`README.md`](README.md)。

---

## 快速开始

```bash
# 1. 环境准备（免 sudo）：SDK 组件 + vendored llama.cpp
bash tools/bootstrap.sh

# 2. 拉取模型与运行时资产
bash tools/fetch-models.sh all

# 3. 选择模型集并打包进 APK
bash tools/package-models.sh --full   # Full：ASR + LLM + TTS
# 或
bash tools/package-models.sh --lite   # Lite：ASR + TTS，不含 LLM

# 4. 构建对应变体（Lite 仅 arm64-v8a）
bash tools/gradlew.sh :app:assembleFullDebug
# 或
bash tools/gradlew.sh :app:assembleLiteDebug

# 5. 校验（含冻结约束静态扫描）
bash tools/verify-models.sh
```

### Full 与 Lite

| 变体 | 模型集 | 说明 |
|---|---|---|
| `full` | ASR + LLM + TTS | 完整离线语音对话 |
| `lite` | ASR + TTS | 不含 LLM，APK 更小；默认规则回复，可在设置页按需下载 Qwen3-0.6B 后启用完整对话 |

两个变体都必须先跑对应的 `package-models.sh`；`--lite` 会移除
`assets/install/` 下所有 `.gguf`，构建后可用
`unzip -l .../app-lite-debug.apk | grep '\.gguf$'` 复核。

Lite 包默认不联网；只有用户在设置页主动下载 Qwen3-0.6B 时，Lite 清单才申请
`INTERNET`（Full 不申请网络权限）。下载校验通过并重启后自动启用 LLM。

## 架构

```text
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
| ABI | arm64-v8a（Lite）；arm64-v8a + x86_64（Full） |

## 模型

| 用途 | 模型 | 体积 |
|---|---|---|
| LLM | Qwen3-0.6B Q4_K_M | 397MB |
| ASR | SenseVoice-Small int8 | 242MB |
| TTS | Kokoro-82M multi-lang v1_1 int8 | 215MB |

Full 合计约 854MB，Lite（不含 LLM）约 457MB（未压缩资产，十进制字节）。

模型来源与体积见 `tools/fetch-models.sh`。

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

---

[English](README.md) | **简体中文**
