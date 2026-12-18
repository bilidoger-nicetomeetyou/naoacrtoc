# naoacrtoc — Android 桌面宠物（llama.cpp 离线多语语音对话）

[English](README.md) | **简体中文**

完全离线的桌面宠物：麦克风输入 → 小模型推理 → 语音输出，支持中英多语种。
**不使用系统 TTS / 系统 ASR**（冻结约束 F-02），语音能力全部由设备本地的神经模型提供。

应用内文案默认英文，可通过系统或应用语言设置切换为简体中文；英文文档见
[`README.md`](README.md)。

---

## 特性

- **装好后离线运行**：语音识别、推理、语音合成都留在设备本地；只有用户主动点击
  **下载模型** 时才联网，语音与聊天内容不上传。
- **安装包不内置权重**：APK 只带模型清单。首次启动从 `hf-mirror.com` 下载约
  434 MiB 的语音包；Qwen3-0.6B 大模型是单独的约 409 MiB 可选下载。
- **悬浮宠物**：前台服务让宠物浮在其他应用之上；点按说话，长按打开主界面。
- **连续对话**：可选免提模式，说完自动继续听。
- **双语界面与语音**：默认英文界面，提供简体中文（`zh-CN`）翻译与应用内语言切换。
- **两个变体**：`full` 保留完整模型管理界面，支持 `arm64-v8a` + `x86_64`；
  `lite` 精简界面，仅 `arm64-v8a`。两者都按需下载同一套模型。
- **无账号、无遥测**：语音与聊天内容不出设备；两个变体都只为用户主动发起的
  模型下载申请 `INTERNET`。

## 状态

项目仍在持续开发。构建与界面行为已在 Android 17（API 37）模拟器上验证；暂无商店发布，
已签名的 Lite APK 通过
[GitHub Releases](https://github.com/bilidoger-nicetomeetyou/naoacrtoc/releases) 分发。
源码仓库不跟踪 APK 与模型资产。构建状态、首次启动下载与已知限制见
[RELEASE-NOTES.md](RELEASE-NOTES.md)。

## 下载安装

从 [naoacrtoc v1.0.2](https://github.com/bilidoger-nicetomeetyou/naoacrtoc/releases/tag/v1.0.2)
下载已签名的 Lite APK：

- `naoacrtoc-1.0.2-lite-arm64.apk` — 41,816,950 字节，`arm64-v8a`，
  Android 8.0+（minSdk 26）。
- SHA-256：
  `9ea2f700c3dc8127e5625e1820f233004ad3675199ba6706ddd5edd7cea8c656`。
- 安装前请用同目录的 `SHA256SUMS` 校验。下载速度取决于网络；即使使用镜像或
  加速器，也要用发布页的哈希复核。
- 可选：用 [Obtainium](https://github.com/ImranR98/Obtainium) 跟踪新版本——
  `obtainium://add/https://github.com/bilidoger-nicetomeetyou/naoacrtoc`。

APK 不内置模型权重。首次启动下载约 434 MiB 的语音包；可选 Qwen3-0.6B 大模型
另需约 409 MiB。已知限制见 [RELEASE-NOTES.md](RELEASE-NOTES.md)。

## 快速开始

```bash
# 1. 环境准备（免 sudo）：SDK 组件 + vendored llama.cpp
bash tools/bootstrap.sh

# 2. 应用使用的运行时 AAR（模型权重在首次启动后下载）
bash tools/fetch-models.sh runtime

# 3. 构建不含权重的 APK（模型在首次启动后下载）
bash tools/gradlew.sh :app:assembleLiteDebug
# 或
bash tools/gradlew.sh :app:assembleFullDebug

# 4. 静态与冻结约束校验。运行 `--static-only` 无模型检查；
#    有本地资产时无需该参数。
bash tools/verify-models.sh --static-only
```

`tools/fetch-models.sh all` 只在本地探针、离线测试或可选的「内置模型特殊构建」
中需要。

### 首次启动

1. 安装 APK 并打开应用。
2. 点击 **下载语音模型**（约 434 MiB）。支持断点续传；每个文件落位前都会校验
   精确字节数与 SHA-256。
3. 可选：进入 **设置 → 可选大模型**，下载 Qwen3-0.6B（约 409 MiB），启用完整
   对话（否则使用规则回复）。

下载中断、校验失败或空间不足时，请见
[docs/TROUBLESHOOTING.md](docs/TROUBLESHOOTING.md)。

下载源：`hf-mirror.com`（语音：`csukuangfj`；大模型：`ggml-org`）。清单固定在
`app/src/main/assets/model-manifest.json`，由 `tools/gen-model-manifest.py`
生成。

### 可选：内置模型特殊构建

离线演示或无网络设备仍可用 `tools/package-models.sh` 把权重复制到
`assets/install/` 再构建。这**不是**正式发布路径；官方 APK 不内置 ASR/TTS/LLM
权重。

```bash
bash tools/fetch-models.sh all
bash tools/package-models.sh --lite   # 或 --full
bash tools/gradlew.sh :app:assembleLiteDebug
```

### Full 与 Lite

| 变体 | ABI | 界面 | 模型 |
|---|---|---|---|
| `full` | `arm64-v8a` + `x86_64` | 完整模型管理与推理参数 | 首次启动下载；LLM 可选 |
| `lite` | `arm64-v8a` | 精简界面 | 首次启动下载；LLM 可选 |

两个变体在语音包安装完成后都先提供离线 ASR + TTS，都可以在设置页追加
Qwen3-0.6B。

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

| 用途 | 模型 | 下载体积 |
|---|---|---|
| LLM（可选） | Qwen3-0.6B Q4_0（`ggml-org/Qwen3-0.6B-GGUF`） | 409 MiB |
| ASR | SenseVoice-Small int8，2024-07-17 | 228 MiB |
| TTS | Kokoro-82M multi-lang v1_1 int8 | 205 MiB |

基础语音包（ASR + TTS，含 `espeak-ng-data` 与 jieba 词典）约 434 MiB；
LLM 单独下载。`app/src/main/assets/model-manifest.json` 是文件路径、字节数、
SHA-256 与 HTTPS 地址的唯一来源。模式与校验规则见
[docs/model-manifest.md](docs/model-manifest.md)。

## 隐私

- 麦克风音频由下载到本地的 ASR 模型处理。
- 聊天记录与合成音频保存在应用存储中。
- 两个变体都只为用户主动发起的 `hf-mirror.com` 模型下载申请 `INTERNET`；
  音频与聊天内容不上传。
- 日志与崩溃报告仅保留在本地：无崩溃上报 SDK、无遥测、不自动上传。本地日志采集、
  脱敏清单与报告模板见 [docs/crash-reporting.md](docs/crash-reporting.md)。
- 模型下载仅允许 HTTPS，拒绝越界路径，并在使用前校验 SHA-256。

## 贡献

欢迎贡献。构建、测试与提交流程见 [CONTRIBUTING.md](CONTRIBUTING.md)，社区行为准则见
[CODE_OF_CONDUCT.md](CODE_OF_CONDUCT.md)。使用问题请到
[Discussions](https://github.com/bilidoger-nicetomeetyou/naoacrtoc/discussions)，
可复现缺陷与功能建议请使用 issue 模板；带有 `good first issue` 标签的任务适合第一次参与。

安全问题请见 [SECURITY.md](SECURITY.md)，不要在公开 issue 中写利用细节、音频、
转写文本或密钥。

## 治理

本项目沿用 DisSleepyCat 的治理体例：

- `AGENTS.md` — 强制总纲（冻结面规则、门禁语法、命令白名单）
- `.opencode/agent/*.md` — 7 个角色专项指令
- `framework/docs/adr/` — 架构决策记录（ARCH + SEC 双签）
- `framework/freeze/` — 冻结面定义 F-01 ~ F-08
- `framework/docs/PROJECT-000/` — 架构基线、任务卡、风险与门禁
- `framework/STATUS.yaml` — 全局进度

**任何参与本项目的 Agent 开工前必须先读 `AGENTS.md`；人类贡献者请同时阅读
[CONTRIBUTING.md](CONTRIBUTING.md)。**

## 许可

代码 MIT。模型各自遵循其原始许可证（Apache-2.0 / MIT），详见
`THIRD_PARTY_NOTICES.md` 与
`framework/docs/PROJECT-000/05-risk-and-gates.md` 供应链登记表。

---

[English](README.md) | **简体中文**
