# ADR-022：模型后置下载、APK 去权重化与运行期模型源修订

| 项 | 值 |
|---|---|
| 状态 | **ACCEPTED（用户直授 2026-12-10；ARCH/SEC 复签 2026-12-12）** |
| 日期 | 2026-12-10 |
| 冻结面 | F-03（权限 allowlist）/ F-06（模型不入 APK）/ F-07（运行期源顺序修订） |
| 取代 | ADR-013；ADR-005 的 F-07 第 1、3 条 |
| 关联 | ADR-009（下载器，DRAFT）、ADR-019、ADR-020 |

## 背景

- 用户直授（2026-12-10）：「安装包过大，修改项目为模型集成大模型，安装后在
  https://hf-mirror.com/ggml-org 下载」。
- Lite debug APK 实测 611,492,412 B，其中 `assets/install` 456,864,002 B；
  商店/侧载分发与模型更新成本高。
- F-07 原将 HuggingFace 列为默认关闭；现已实测 `hf-mirror.com` 可达
  （元数据、LFS 指针、文件头与测试样本），且用户明确指定该源。
- ADR-013 的「全量权重随包」与 F-06「模型运行时不打包进 APK」长期冲突；
  本次一并收敛。

## 决策（冻结条款）

1. **正式 APK 不包含 ASR/TTS/LLM 权重**。`assets/` 只保留：
   - `model-manifest.json`（schema=1；包 id、相对路径、HTTPS URL、精确字节数、
     SHA-256）；
   - 既有 VAD 等小体积运行时资产。
2. **运行期模型源（修订 F-07）**：
   - 默认 `https://hf-mirror.com`；
   - 语音：`csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17`
     + `csukuangfj/kokoro-int8-multi-lang-v1_1`；
   - LLM：`ggml-org/Qwen3-0.6B-GGUF` 的 `Qwen3-0.6B-Q4_0.gguf`。
   - **构建期仍禁止依赖 HuggingFace**：清单由 `tools/gen-model-manifest.py`
     离线生成并提交，构建只读 JSON，不访问网络。
3. **下载协议**：
   - 仅 HTTPS；拒绝绝对路径、`.`/`..`、空段与 canonical 越界；
   - 逐文件精确字节数 + SHA-256；校验通过才 `.part` → 正式文件原子落位；
   - 支持断点续传、失败重试、磁盘空间预检；进程被杀保留 `.part`；
   - 多路 Range 并发不作为门禁要求；单连接顺序下载足以满足 434 MiB 首装
     （ADR-022 修订 F-07 第 5 条）；
   - 不覆盖/不删除用户自选模型目录；不读取、不上传语音与聊天内容。
4. **安装完成判据**：
   - `ModelInstaller.markInstalled` 以 base 包全量文件写入 `.install-manifest`；
   - `ModelPaths.root` 只在内部安装完整时信任内部目录；
   - 旧版（ADR-013）已解压模型若文件齐全，重建清单直接接管，不强制重新下载；
   - 旧版 Full 内置的 `Qwen3-0.6B-Q4_K_M.gguf` 继续被识别为可用 LLM
     （`ModelInstaller.existingLlmName`），升级后不会静默退回规则回复。
5. **首启流程**：
   - `MainScreen` 在模型不完整时显示 `ModelSetupScreen`；
   - 用户点击后才联网下载 base 包（约 434 MiB）；
   - LLM 作为可选包（约 409 MiB）在设置页下载；两个变体都不再内置 LLM。
6. **网络权限**：
   - Full/Lite 都在主清单声明 `INTERNET`，仅用于用户主动下载；
   - 删除「Full 无网络权限」的旧文案与隐私承诺。
7. **分发边界**：
   - 官方发布只走 `assemble*Release` + 用户签名；
   - `assets/install` 与 `tools/package-models.sh` 仅保留给开发者/离线特殊构建，
     不进入正式发布清单。

## 理由

1. APK 从约 611 MB 降到与 native 库同量级；首次下载 434 MiB
   可续传，失败不重下全部。
2. 模型更新不再要求重发 APK；清单可独立审阅、替换与回滚。
3. 清单是纯数据，SHA-256 固定，供应链可审计；构建期不依赖外部网络。
4. 用户明确指定 `hf-mirror.com`，且该源当前可达；保留 `package-models.sh`
   作为无网设备与演示环境的回滚面。

## 替代方案（被拒）

| 方案 | 拒绝原因 |
|---|---|
| 继续全量随包（ADR-013） | APK >600 MB（Full >3 GB）；分发/更新成本高；与 F-06 冲突 |
| 只移除 LLM，保留 ASR/TTS | 仍约 457 MB；用户主诉是安装包过大 |
| 从 GitHub Releases 下载 | 单个资产 >100 MB 受限；发布写操作需人工审批；速度不稳定 |
| 下载整仓 tar/zip | 无逐文件续传；TTS 仓 378 个文件；失败重下成本高 |
| 明文 HTTP / 自签镜像 | 可被 MITM 替换权重；违反 HTTPS-only |
| 仅校验大小，不校验 SHA-256 | 截断/损坏/替换无法发现，native 崩溃风险 |
| 首装静默下载 | 违背「用户主动点击才联网」的隐私承诺与移动网络成本 |
| 保留 HF 默认关闭、仅用户配置 | 与用户 2026-12-10 直授冲突；首启无法开箱可用 |

## 影响

- APK：移除 `assets/install` 约 457 MB（Lite）/ 854 MB（Full）；正式包只含
  native 库、UI 资源与清单。实测 Lite debug 包 173,832,551 B（165.8 MiB），
  较旧包 611,492,412 B 减少 71.6%；包内仅剩 VAD `silero_vad.onnx`。
- 首启：需网络与约 434 MiB 空间；无网设备走可选内置特殊构建。
- 运维：`model-manifest.json` 随模型版本更新，需重新生成并复核 SHA。
- 合规：模型仍按上游许可证分发；代码仍为 MIT。
- 回滚：保留 `package-models.sh` 与 `ModelInstaller.install()`，可构建内置模型包。

## 冻结与验证

- `ModelCatalogTest`：拒绝 http、越界路径、坏 SHA、重复路径、空包；校验仓库
  清单含 base/llm 与 `hf-mirror.com` URL。
- `ModelDownloaderTest`：续传、大小、SHA、原子落位、越界拒绝。
- 构建后 `unzip -l app-lite-release.apk | grep -E '\.(onnx|gguf|bin)$'` 不得
  出现模型权重（VAD 例外）。
- 真机首启：无网 → 显示下载页；有网 → 下载完成进入主界面；中断 → 重试续传。
- ASR 选型：`2024-07-17` int8（239,233,841 B，SHA-256 `c71f0ce0…`）在
  sherpa-onnx 上中英回环识别全部正确；`2025-09-09` int8 输出错乱，不采用。
- 下载后 `.install-manifest` 覆盖 377 个 base 文件；`ModelPaths.root` 返回内部目录。
- 旧版升级：已解压模型不被重复下载；清单迁移成功。
- 门禁：G-00-005（源可达）、G-04-004（SHA 不匹配拒绝）、G-04-005（来源记录）。

## 关联

- 取代：ADR-013（模型随 APK 分发）；部分修订 ADR-005 / F-07（运行期源顺序）。
- 依赖：ADR-009（下载器，DRAFT）、ADR-019（TTS 单档）、ADR-020（TTS 选型）。
- 代码：`ModelCatalog`、`ModelDownloads`、`ModelDownloader`、`ModelInstaller`、
  `ModelSetupPage`、`tools/gen-model-manifest.py`。

## 2026-12-12 补充：F-03 权限 allowlist 与 ARCH/SEC 复核

ADR-022 第 6 条新增 `INTERNET` 后，F-03 的实际权限集合为 8 项。本补充把
已经存在的 8 项写入冻结基线，**不新增任何权限**：

| # | 权限 | 用途 |
|---|---|---|
| 1 | `SYSTEM_ALERT_WINDOW` | 悬浮桌宠（ADR-001） |
| 2 | `RECORD_AUDIO` | 自研 ASR 输入（ADR-006） |
| 3 | `FOREGROUND_SERVICE` | 常驻前台服务 |
| 4 | `FOREGROUND_SERVICE_MICROPHONE` | 录音前台服务类型 |
| 5 | `FOREGROUND_SERVICE_SPECIAL_USE` | 麦克风被拒时维持常驻（W6g） |
| 6 | `POST_NOTIFICATIONS` | Android 13+ 前台服务通知 |
| 7 | `INTERNET` | **仅**用户主动模型下载（HTTPS-only） |
| 8 | `READ_EXTERNAL_STORAGE`（maxSdk 32） | 自选模型便捷列表；SAF 为主路径（ADR-015） |

**变更方式**：F-03 原为“5 项不得追加”，ADR-015 扩到 6 项，W6g 扩到 7 项，
ADR-022 第 6 条扩到 8 项；本补充只把现状登记为显式 allowlist。任何第 9 项权限
或新的网络用途都必须新增 ADR 并重新做 SEC 复核。

**ARCH 复核（2026-12-12）**：无模块拓扑变化；网络调用仍在
`app/src/main/java/com/naoacrtoc/app/speech/ModelDownloader.kt`，下载器仍是唯一
网络出口。

**SEC 复核（2026-12-12）**：

- 网络 API 仅出现在 `ModelDownloader.kt`；`core`、`llamacpp`、UI 无
  `HttpURLConnection` / `OkHttp` / `Socket` / `WebView`。
- 仅 HTTPS；非 HTTPS 重定向在运行期拒绝；loopback HTTP 仅测试旁路。
- manifest 未开启 `usesCleartextTraffic`；targetSdk 36 默认禁止明文。
- 无 OkHttp / Retrofit / Ktor / Volley 等额外网络库依赖；无 Firebase /
  Crashlytics / Sentry / analytics / ad SDK。
- 不上传音频、转写、prompt 或设备信息。
- `READ_EXTERNAL_STORAGE` 仍受 `maxSdkVersion=32` 限制。
- 结论：**PASS**。F-03 allowlist 之外的新权限或新网络用途一律阻断。

**工具门禁**：`bash tools/verify-models.sh --static-only` 现在校验 8 项 allowlist、
网络 API 仅出现在 `ModelDownloader.kt`、无额外网络库、未开启明文流量；负向测试
（多一项权限 / 下载器外网络 API / `usesCleartextTraffic="true"`）均按预期失败。
