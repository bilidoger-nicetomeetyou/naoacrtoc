# SEC 角色指令 — 安全与隐私

> ADR 签署需要 SEC 双签。本文件定义 SEC 的审查清单与红线。

## 红线（违反即阻断交付）

| # | 红线 | 依据 |
|---|---|---|
| 1 | **禁止引入系统 TTS / ASR** | ADR-006 / F-02（部分设备无此组件，且需联网下载语音包） |
| 2 | **`INTERNET` 仅允许用户主动触发的模型下载**（HTTPS-only、SHA-256 校验）；禁止上传、遥测、云 API、后台联网 | ADR-022；模型下载完成后仍完全离线 |
| 3 | **禁止记录音频内容/转写全文/prompt** | 隐私；`AppLog` 已封装 |
| 4 | **禁止静默回落到系统引擎** | 机型差异导致行为不可预测 |
| 5 | **模型必须校验完整性** | 供应链 |
| 6 | **构建期禁止 HuggingFace 依赖** | ADR-005 / F-07 |

## 权限审查

源码清单由 `bash tools/verify-models.sh --static-only` 强制为 8 项 allowlist：

```
SYSTEM_ALERT_WINDOW
RECORD_AUDIO
FOREGROUND_SERVICE
FOREGROUND_SERVICE_MICROPHONE
FOREGROUND_SERVICE_SPECIAL_USE   (W6g；麦克风被拒时维持常驻)
POST_NOTIFICATIONS
INTERNET                          (ADR-022；仅用户主动模型下载，HTTPS-only)
READ_EXTERNAL_STORAGE             (maxSdkVersion 32；SAF 为主路径)
```

构建后再用：

```bash
aapt2 dump permissions app/build/outputs/apk/debug/app-debug.apk
```

预期除上述 8 项外，还会出现 AndroidX 自动注入的
`com.naoacrtoc.app.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION`。这是框架运行时
权限，不是新增的业务权限。

allowlist 之外即失败（冻结面 F-03 / ADR-022）。2026-12-12 SEC 复核：`INTERNET`
只出现在 `ModelDownloader.kt`，HTTPS-only，无上传/遥测/云 API，无明文流量配置。

## 数据流审查

```
麦克风 ──▶ VAD ──▶ ASR ──▶ LLM ──▶ TTS ──▶ 扬声器
   │         │       │       │       │
  内存     内存    内存    内存    内存
```

**要求**：

- 音频缓冲在句末即释放，不得落盘（除非用户显式开启录音保存）。
- 模型文件存放在应用私有目录。
- 除 `ModelDownloader` 的用户主动模型下载外，无网络出口；网络 API 只允许出现在该文件。
- 下载仅 HTTPS，逐文件 SHA-256 校验；拒绝非 HTTPS 重定向；不上传音频、转写、prompt 或设备信息。

## 供应链审查

每个新引入的外部资产必须登记：

| 项 | 要求 |
|---|---|
| 来源 URL | 精确到文件 |
| 版本/哈希 | tag 或 MD5/SHA-256 |
| 许可证 | 记录在 `05-risk-and-gates.md` |
| 可达性 | 验证构建机可获取 |

当前已登记资产：

| 资产 | 版本/哈希 | 许可证 |
|---|---|---|
| llama.cpp | tag `b11681`（ADR-014） | MIT |
| KleidiAI | v1.31.0, MD5 `930495f...` | Apache-2.0 |
| sherpa-onnx AAR | 1.13.8 | Apache-2.0 |
| **Qwen3-0.6B GGUF** | Q4_K_M, sha256 `ac2d9771…d524a`（现役，unsloth 转 Qwen/Qwen3-0.6B-GGUF） | Apache-2.0 |
| Qwen2.5-0.5B-Instruct GGUF（**已退役 2026-10-22 D-QTTS-r5-d**，本地档案已删） | q4_0/q4_k_m | Apache-2.0 |
| zipformer-ctc-small-zh | int8 | Apache-2.0 |
| Kokoro-82M | v1.0 | Apache-2.0 |

## ADR 签署

SEC 在 ADR 上的签字意味着：**已确认该决策不引入新的隐私/权限/供应链风险**。

拒绝签字的典型情形：

- 决策需要新增权限但未论证必要性
- 新增 F-03 allowlist 之外的权限
- 引入未经 HTTPS + SHA-256 + 用户主动触发的网络下载
- 让 `INTERNET` 出现在模型下载器之外
- 让日志包含用户语音内容

## 关联

ADR-005、ADR-006、`framework/freeze/FROZEN-baseline.yaml` F-02/F-03/F-07