# LLM 选型与替换记录（R-LLM-01，2026-10-20）

> 需求来源：用户反馈「当前大模型体验很差，测试其他大模型替换提升应用」。
> 本文是决策证据链：候选 → 真机 bench → 结论 → 传播影响 → 冻结面影响。

## 1. 原状与体验差归因

原模型 `qwen2.5-0.5b-instruct-q4_k_m`（468MB）：

| 归因 | 证据 |
|---|---|
| 0.5B 本底弱 | 回复空洞（"你好，怎么了？"级）；极短输入首采样即 EOS |
| prompt 整体 takeLast(300) 截断 | 389→300 字符那次把 system 人格与 `<|im_start|>` 模板标记一起切掉，带病 prefill |

## 2. 候选（ModelScope 直达，禁 HuggingFace ✓）

| 候选 | 大小 | 来源仓 |
|---|---|---|
| Qwen3-0.6B-Q4_K_M | 378MB | unsloth/Qwen3-0.6B-GGUF |
| Qwen3-0.6B-Q8_0 | 609MB | Qwen/Qwen3-0.6B-GGUF (官方) |
| LFM2-1.2B-Q4_K_M | 697MB | LiquidAI/LFM2-1.2B-GGUF |
| LFM2-350M-Q8_0 | 361MB | LiquidAI/LFM2-350M-GGUF |
| Llama-3.2-1B-IQ4_XS | 708MB | bartowski Llama-3.2-1B-Instruct-GGUF |

vendored llama.cpp b6999 架构覆盖：Qwen3 ✓、LFM2 ✓（models/lfm2.cpp）、Gemma3N ✓。

## 3. 真机 bench（`--ez llmbench true`，OnePlus 5T d5b395cf，4 threads，nCtx 2048）

统一人格 system prompt + 同构 chat 模板（每模型按家族套模板），
每问 `prefill(全量) → generate(96 tok, 0.7)`，与生产状态机同构。

### 探针过程暴露的两个生产级缺陷（已修）

1. **JNI MUTF-8 abort**：LFM2 byte-token 使 `NewStringUTF` 崩进程
   `illegal continuation byte 0`。emoji（4 字节 UTF-8）同雷——qwen2.5 出
   emoji 即生产崩溃。修复：`llamacpp_jni.cpp::to_mutf8()` 消毒层，token
   回调与 generate 返回值双处。
2. **prompt 截断切模板**：钳制改在 `PetPromptBuilder` 用户段（200 字符，
   ≈200 tok，总预算 ≈600 tok 远小于 n_ctx），端口层 takeLast 退化为
   永不触发防线。

### bench 结论

| 候选 | 载入 | prefill(热) | 生成速度 | 输出质量 | 判定 |
|---|---|---|---|---|---|
| **Qwen3-0.6B-Q4_K_M** | 846ms | ~500ms | **40.7 字符/s** | 汪汪！小猫咪叫汪汪！／喵呜，心情不好呢！／让我们玩捉迷藏！ | **采用** |
| Qwen3-0.6B-Q8_0 | 1.7s | ~450ms | 30.5 字符/s | 同级但偶带舞台括号、RAM +455MB | 备胎 |
| Llama-3.2-1B-IQ4_XS | 1.8s | 981ms | 10.7 字符/s | 「你知道我想象你是好人吗」级胡话、不守短句 | 弃 |
| LFM2-1.2B-Q4_K_M | 0.4s | 5.5s(首) | — | 第2问必 `prefill err=4` | 弃 |
| LFM2-350M-Q8_0 | 0.3s | 1.8s | — | 第2问必 `prefill err=4`、输出「你叫小家！」 | 弃 |

Qwen3 特殊参数实证：

- **/no_think 官方软开关（system 尾）** 是唯一可靠关闭思考的方式；
  assistant 段注入空闭合块**无效**（think 照跑，96 token 被思考吃穿）。
- 关闭后输出固定残留一个空思考标记对（开/闭标记码点实测为 ASCII 序列
  U+003C,74,68,69,6E,6B,3E 与其闭段；`LlamaLlmPort.ThinkStripper` token 层剥除）。
- Q8 与 Q4 输出质量同级，Q4 速度 +33%、RAM −455MB → Q4 上位。

## 4. 传播影响（落地件）

| 件 | 变更 |
|---|---|
| 资产 | `models/llm/Qwen3-0.6B-Q4_K_M.gguf`（.done 齐）；旧 qwen2.5 归档 `models/llm/archive/`（不入 Git） |
| APK | `assets/install/llm/Qwen3-0.6B-Q4_K_M.gguf` 379MB（package-models.sh）；qwen2.5 移除；APK 总模型 647MB |
| ModelInstaller | `LLM_GGUF` 常量 + REQUIRED 更新（ADR-013 自解压路径不变） |
| LlamaLlmPort | 默认 gguf=LLM_GGUF；Qwen3 自动启 ThinkStripper |
| PetPromptBuilder | 用户段 200 字符钳制；`noThink` flags（三个调用点全 true） |
| fetch-models.sh / verify-models.sh | llm 组切 unsloth 仓 Qwen3；校验条目更新 |
| 探针 | 新增 `LlmBench.kt`（`--ez llmbench true`） |

## 5. 门禁实测（G-10 回归，新模型装机后）

```
PETLOOP_DONE passed=6/6 firstAudio=1960ms bytes=64064 sentences=1
G-10-001..006 = PASS（全绿）
```
对比旧模型：首音频 2320ms → **1960ms**；回答「小猫咪叫"咪咪"。」带引号
标点、语义贴合（旧 0.5B 高频退化靠 temp=0 重试兜底）。
实测断言 6 / 通过 6 / 注入自检捕获 0。

## 6. embeddinggemma-2 判定（用户指定测试项）

`https://hf-mirror.com/google/embeddinggemma-2`（hf-mirror 2026-10 已恢复可达）：

- GGUF 头部 4MB Range 解析实证：`general.architecture = "gemma-embedding2"`，
  `tokenizer.ggml.model = "gemma4"`，text 骨干 271M，Apache-2.0；
- 它是**向量模型**（feature-extraction，768 维 MRL，多模态含音频编码器），
  **不做自回归生成**——物理上不能替代聊天 LLM；
- vendored b6999 仅 GEMMA/GEMMA2/GEMMA3/GEMMA3N → **加载必拒**；
  未来集成 = llama.cpp 升级（fork + ADR）+ JNI embed/pooling API；
- 潜在场景：语义记忆检索 / 意图路由 / 音频事件指纹（R-13 R-16 关联），
  均为独立特性排期，不在本轮替换范围。

## 7. 冻结面影响

无。推理引擎仍为自编译 llama.cpp（ADR-003）；模型文件不属于冻结面
（AGENTS §5 红线只锁引擎），资源获取仍走 ModelScope（ADR-005，F-07）。

## 8. 门禁编号登记

- 实测：G-10-001..006（复跑，见 §5）；G-00-001 静态扫描 verify-models.sh PASS。
- NOT_RUN：无；全部断言均为实测。
