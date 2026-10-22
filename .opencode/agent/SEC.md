# SEC 角色指令 — 安全与隐私

> ADR 签署需要 SEC 双签。本文件定义 SEC 的审查清单与红线。

## 红线（违反即阻断交付）

| # | 红线 | 依据 |
|---|---|---|
| 1 | **禁止引入系统 TTS / ASR** | ADR-006 / F-02（部分设备无此组件，且需联网下载语音包） |
| 2 | **禁止使用 `INTERNET` 权限** | 离线产品；一旦联网权限出现，"离线"承诺即失效 |
| 3 | **禁止记录音频内容/转写全文/prompt** | 隐私；`AppLog` 已封装 |
| 4 | **禁止静默回落到系统引擎** | 机型差异导致行为不可预测 |
| 5 | **模型必须校验完整性** | 供应链 |
| 6 | **构建期禁止 HuggingFace 依赖** | ADR-005 / F-07 |

## 权限审查

```bash
# 权限集合必须恰为 5 项
aapt2 dump permissions app/build/outputs/apk/debug/app-debug.apk
```

预期：`SYSTEM_ALERT_WINDOW`、`RECORD_AUDIO`、`FOREGROUND_SERVICE`、
`FOREGROUND_SERVICE_MICROPHONE`、`POST_NOTIFICATIONS`。

多一项即失败（冻结面 F-03）。

## 数据流审查

```
麦克风 ──▶ VAD ──▶ ASR ──▶ LLM ──▶ TTS ──▶ 扬声器
   │         │       │       │       │
  内存     内存    内存    内存    内存
```

**要求**：

- 音频缓冲在句末即释放，不得落盘（除非用户显式开启录音保存）。
- 模型文件存放在应用私有目录。
- 无任何网络出口。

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
| KleidiAI | v1.14.0, MD5 `45e1106...` | Apache-2.0 |
| sherpa-onnx AAR | 1.13.8 | Apache-2.0 |
| **Qwen3-0.6B GGUF** | Q4_K_M, sha256 `ac2d9771…d524a`（现役，unsloth 转 Qwen/Qwen3-0.6B-GGUF） | Apache-2.0 |
| Qwen2.5-0.5B-Instruct GGUF（**已退役 2026-10-22 D-QTTS-r5-d**，本地档案已删） | q4_0/q4_k_m | Apache-2.0 |
| zipformer-ctc-small-zh | int8 | Apache-2.0 |
| Kokoro-82M | v1.0 | Apache-2.0 |

## ADR 签署

SEC 在 ADR 上的签字意味着：**已确认该决策不引入新的隐私/权限/供应链风险**。

拒绝签字的典型情形：

- 决策需要新增权限但未论证必要性
- 引入需要网络下载的运行时
- 让日志包含用户语音内容

## 关联

ADR-005、ADR-006、`framework/freeze/FROZEN-baseline.yaml` F-02/F-03/F-07