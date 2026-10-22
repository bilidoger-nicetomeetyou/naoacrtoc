# ADR-012 — Prefill 与生成分离优化，KV 前缀缓存复用

| 项 | 值 |
|---|---|
| 状态 | **ACCEPTED** |
| 日期 | 2026-10-17 |
| 冻结面 | F-13（推理路径性能义务）、F-14（推理热路径接线要求） |
| 签署 | ARCH-001 ✔ / SEC-001 ✔ |
| 触发 | 端到端接线后实测：prefill 比生成还慢 |

## 背景

ADR-011 把注意力引向调度层（流式合成、句级流水线）。接线完成后测量端到端，
暴露出一个此前**从未被单独测量**的瓶颈：

```
prefill 3056ms  ←  比 generate 1101ms 还慢
```

prefill 只处理约 50~60 个 token，用了 3 秒，按 26 tok/s 计。
对一个 0.5B 模型，批处理 prefill 正常应在数百 tok/s ——
即**每轮对话有 3 秒花在了本该被缓存的计算上**。

## 决策（冻结条款）

- **F-13 推理路径性能义务**：
  1. prefill **必须**启用 KV 前缀缓存复用：与上一轮相同的 token 前缀禁止重算。
  2. batch 的 logits **只对最后一个 token 打开**，禁止对全部 token 请求 logits。
  3. 前台服务启动**必须**执行一次预热 prefill，使第一轮也命中缓存。
  4. prefill 与 generate 的线程数**分别**测量、分别取值，不得共用一个经验值。
  5. 新增推理路径变更时，门禁**必须**包含 prefill 与 generate 两个独立数字。
- **F-14 推理热路径接线要求**：
  1. `LlmPort.chat()` 的 token 回调**必须**真正驱动下游流，禁止只累积到缓冲区。
  2. 非挂起的原生 token 回调与挂起的下游处理之间**必须**用 Channel 桥接，
     禁止在回调内 `await`/`runBlocking`（同 F-11-3）。
  3. 端到端链路**必须**有可自动复现的门禁（注入音频），不得依赖真人说话。

## 实测依据（真机 一加5T / 骁龙835 / Qwen2.5-0.5B-Instruct Q4_K_M）

### 三项优化

| 优化 | 前 | 后 | 收益 |
|---|---|---|---|
| logits 只算最后一个 | 1577ms | 1196ms | −24% |
| KV 前缀缓存（第 2 轮起） | 1294ms | 562~855ms | −34%~−57% |
| 启动预热（**第 1 轮**） | 3077ms | 520ms | −83% |

### 端到端

| 指标 | 前 | 后 |
|---|---|---|
| 首轮 prefill | 3077ms | **520ms** |
| LLM 阶段总计 | 5602ms | **2083ms** |
| **首音频延迟** | 6930ms | **3384ms（2.0×）** |

### prefill 线程扩展性（优化后）

| n_threads | 2 | 4 | 6 | 8 |
|---|---|---|---|---|
| prefill 最短 | 2235ms | 1196ms | 1065ms | **969ms** |

prefill 随线程持续扩展 → 算力受限，可继续吃满 8 核；
但 generate 在 4 线程已是最优（F-10），**两者不应共用一个线程数**。

## 被拒替代方案

| 方案 | 拒绝原因 |
|---|---|
| 换 Q4_0 量化以启用 KleidiAI | 实测仅快 5%（prefill 1142→1096ms），而 Q4_0 质量低于 Q4_K_M；收益不抵质量损失。记入 R-15 |
| 只优化 generate | 实测 prefill 是 generate 的 3 倍，是真正的大头 |
| 缩小 system prompt 规避 prefill | 把性能问题转嫁成质量问题；且缓存复用是零成本的正确解 |
| `llama_memory_clear` 后全量重算 | 放弃 34%~83% 的已验证收益 |

## 附带发现（不构成决策，记录备查）

1. **KleidiAI 对 Q4_K_M 完全空转**：加载日志显示
   `tensor 'token_embd.weight' (q5_0) ... cannot be used with preferred buffer type CPU_KLEIDIAI`。
   KleidiAI 仅实现 `GGML_TYPE_Q4_0` 的 repack 内核，而 Q4_K_M 的张量是 q5_0/q4_K/q6_K。
   ADR-003 引入 KleidiAI 时未验证其对所选量化格式的实际生效情况 —— 属 ADR-003 的遗留缺口。
2. **sherpa OfflineRecognizer 不可按帧喂**：zipformer 前置卷积要求时间维足够，
   逐 20ms 帧 `acceptWaveform`+`decode` 会抛 `Invalid input shape: {2,80}`。
   正确用法是整段音频在 `finish()` 一次性送入，VAD 只负责决定切段时机。

## 影响

- `ConversationEngine` / `InjectedConversation` 启动即 `warmUp()`。
- `LlmPort` 接口签名补入 `prompt` 参数（人格由 `PromptBuilder` 负责，见 ADR-001 边界精神）。
- 后续若换更大模型，prefill 成本会上升，本 ADR 的缓存复用价值**只会增加**。

## 冻结与验证

| 门禁 | 断言 |
|---|---|
| G-08-001 | 第 2 轮 prefill < 第 1 轮的 0.7 倍 |
| G-08-002 | 启动预热后，第 1 轮 prefill < 800ms |
| G-08-003 | 端到端首音频延迟 < 4000ms |
| G-08-004 | KV 复用后多轮答案无串味（人工核对，见 G-08 实测记录） |

## 关联

ADR-010（引擎选型按 RTF）、ADR-011（延迟优化优先）、ADR-002/F-04（推理线程）、
ADR-003（KleidiAI，其量化格式前提在本 ADR 中被证伪）、
`llamacpp/src/main/cpp/llamacpp_jni.cpp`、`app/.../llm/LlamaLlmPort.kt`

> **附注（2026-10-22，D-QTTS-r5-d 登记，不改决策段）**：决策段的 prefill 分离/热启动/KV 复用
> 语义维持原样并已被现役 Qwen3 资产复证（r5-c：kvprobe 两轮 4/4 ok=true、prefill 单调降、
> G-08 阈值族全带内）；G-08 记录口径见 04-perf-baseline §7 现役基线。
> LFM 家族 noPrefixReuse 特例已随档案退役成为历史注记（vendored 行为注记保留在 LLM.md）。