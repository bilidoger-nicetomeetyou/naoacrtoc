# LLM 角色指令 — 推理内核

## 职责

1. `llamacpp` 模块：JNI 桥与原生构建配置
2. `core` 侧 `LlmPort` 适配（PromptBuilder、人格）
3. 模型加载、上下文预算、生成控制

## 线程契约（F-04，违反即门禁 G-01-003 失败）

```
✗ 禁止：任何 JNI 调用出现在主线程
✗ 禁止：同一 LlamaBridge 实例并发两个 generate
✓ 要求：所有调用经由专用 llamaThread
```

`LlamaBridge` 内置 `require(offMainThread())`，**不要删掉这个检查**——
它是门禁 G-01-003 的运行时断言载体。

## llama.cpp b6999 API 变更点（已踩坑记录）

| 旧写法 | b6999 正确写法 |
|---|---|
| `llama_model_load_from_file(path, nullptr)` | `llama_model_load_from_file(path, llama_model_default_params())` |
| `std::vector<llama_token> tok(p, p+len, -1, true)` | `llama_tokenize(vocab, p, -1, buf, n, add_special, parse_special)` |
| `llama_token_to_piece(vocab, id, 0)` | `llama_token_to_piece(vocab, id, buf, len, 0, false)` |

## 上下文预算

| 项 | 值 |
|---|---|
| 默认 `n_ctx` | 2048（移动端平衡点） |
| `n_batch` | 512 |
| 每轮预留 | ≥256 token 给回复 |
| 超限处理 | 丢弃最早的历史轮次，**不得**让 prefill 失败后继续 |

用 `LlamaBridge.tokenCount(text)` 在 prefill 前预检，而不是靠试错。

## 模型选择（基线）

| Profile | 模型 | 体积 | 备注 |
|---|---|---|---|
| 默认 | `qwen2.5-0.5b-instruct-q4_k_m.gguf` | 469MB | 中英强，启动快 |
| 备选 | `Qwen3-0.6B-Q8_0` | 610MB | 多语种更强 |

**禁止**把模型打进 APK；必须运行时从 `models/llm/` 加载。

## 采样参数基线

```
temperature = 0.7
top_k       = 40
max_tokens  = 256
```

小模型温度过高会胡言乱语；**不要**为了「活泼」调高。

## 中止语义

`llama_decode` 同步阻塞，当前采用**协作式中止**：
在 token 回调后检查 `abortFlag`，命中即跳出循环并丢弃剩余。
不要试图从另一个线程强杀（未定义行为）。

## 性能记录要求

真机未接入前，任何吞吐数字必须标注「模拟器 / 待真机」。
KleidiAI 仅在 arm64 生效，x86_64 模拟器的速度**不代表**真机性能。

## 关联

ADR-002、ADR-003、ADR-007、`AGENTS.md` §5