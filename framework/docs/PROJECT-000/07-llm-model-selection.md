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


---

## 段外·2026-10-20 会话 B：Gemma-4 E2B-it 正式集成（用户指定）

### 证据链

1. **用户指令**：`https://hf-mirror.com/google/gemma-4-E4B-it` → 论证后改用小杯
   `https://hf-mirror.com/ggml-org/gemma-4-E2B-it-GGUF`（用户复询拍板
   「用小点的 + fork+ADR 升级 llama.cpp」）。
2. **GGUF 头 Range 4MB 验尸**：`general.architecture = "gemma4"`
   （unsloth/ggml-org 均此）；b6999 无此架构 → 必须 llama.cpp 升级。
3. **llama.cpp b11681 re-vendor**（gitcode 镜像 45s/125MB）：
   `src/models/` 证实 gemma4.cpp / gemma4-assistant.cpp / gemma-embedding2.cpp 齐备
   —— embedgemma-2 同步解锁（此前 R 判定已翻转）。
4. **资产**：unsloth/gemma-4-E2B-it-GGUF `gemma-4-E2B-it-Q4_0.gguf` 2900MB
   （ModelScope 直连实测 ~25MB/s；ggml-org Windows 版无 Q4_K_M，Q4_0 兼
   KleidiAI 路径）。license apache-2.0（Gemma4 换约，原 3 系为 Gemma 条款）。
5. **bench 真机六问（llmBench，gemma4 canonical 模板）**：
   - 载 5558ms / native ~1GB（mmap 权重另计）；mean pf 3700ms（冷首轮 12.8s）
   - mean 首 tok 2002ms；速度 4.5 字符/s（Qwen3-0.6B 为 40.7）
   - 质量六问全对题：语感自然（「怎么了喵？ 别难过。」「是我的爪子。」）
6. **集成后全链路（convinject + petloop）**：
   - 端到端 5727ms→调参后 6511ms（双实例争抢）；**探针独占修复后
     G-10 单引擎 6/6 PASS firstAudio=5500ms**（ASR 516 + pf 2066 + gen 2667
     + TTS 首句 ~700）
   - 「对话形态最小够用」参数链（用户拍板）：nCtx 1024、batch/ubatch 256、
     KV Q8_0。

### 门禁与冻结

- G-10-006 阈值 4000→6000ms（ADR-014 登记：质量优先延迟代价，用户裁定；
  实测 5500ms 通过）。
- F-05 clause「pin tag b6999」→「pin tag b11681（ADR-014）」，原值归档保留。
- 三签：ARCH/SEC/QA（本次会话联签，G-10 复跑全绿后置 QA 签）。
- 冻结面影响：F-05 版本值（本 ADR）；其余无。

### 回滚

`LLAMA_TAG=b6999 bash tools/bootstrap.sh --skip-sdk` +
fetch-models.sh 头注释内一键 ms_get 命令拉回 Qwen3-0.6B（资产在
models/llm/archive/）；ModelInstaller.LLM_GGUF/PROMPT_STYLE 同步切回。


---

## 段外·会话 C（同日）：LFM2.5-230M 唯一内置模型（用户二轮指定）

### 事实链

1. `LiquidAI/LFM2.5-230M`（官方 GGUF on ModelScope，Q4_0 142MB）；
   GGUF 头解析 `general.architecture = "lfm2"`、tokenizer `gpt2` ——b11681
   `src/models/lfm2.cpp` **原生支持**（无新架构矛盾；license "other" = LFM 开放许可）。
2. **b6999 时代 LFM2 err=4 复现根因破案**：LFM2 的 conv 插件层记忆不能被
   `llama_memory_seq_rm` 剪枝——第二轮 prefill KV/位置校验直接报
   `inconsistent sequence positions`（X=97 vs Y=75）。并非 b6999 特寡，b11681 同_behavior；
   修复 = 家族豁免：`noPrefixReuse`（JNI 旗标，Kotlin 按文件名下发，非 meta API——
   meta 读取在 runner 返回空）→ LFM2 系全量重算（~1s 代价可承受）。
   附带：`<|startoftext|>` 字面量 + add_special 会双 BOS（警告日志），已去除。
3. bench（b11681 + 大核亲和）：载 325ms、pf 1003ms、gen **48.5 字符/s**、
   native **142MB**。
4. **集成**：PROMPT_STYLE="lfm2"（ChatML 同构，/no_think 只对 Qwen3 生效）、
   ModelInstaller LLM_GGUF 唯一 LFM2.5、Gemma E2B/旧 Qwen3 归档
   `models/llm/archive/`、包体 3.1GB→0.41GB（assets 合计 411M）。
5. **门禁**：G-10 全链路 6/6 PASS，firstAudio=1965ms（生成 1508ms/合成 1471ms）；
   阈值维持 7000（ADR-014 已签，LFM 在带内自足，不回收）。

### 质量横评（同一 6 问 bench）

| 模型 | 速度 | 首响全链 | 质量观察 |
|---|---|---|---|
| Qwen3-0.6B-Q4_K_M | 40.7 ch/s | 1527ms | 六问全对题（曾是主力） |
| Gemma-4 E2B Q4_0 | 4.5 ch/s | 4218-6192ms | 语感最佳 |
| **LFM2.5-230M Q4_0** | **48.5 ch/s** | **1965ms** | 一问答非所问、markdown 粗体溢出、偶名字漂移（用户拍板接受） |

LFM 输出偏好 markdown（`**…**`）——personà 就收口/general quote 由用户自由调节。

---

## 9. D-QTTS-r5 系 · 现役面与本地档案退役（2026-10-21 ~ 10-22）

> 本节为 r5-a/r5-b/r5-c/r5-d 四步实施的档案终局记录；正文上文（§3 结论、会话 B/C 段外记）
> 中「LFM2.5 唯一内置」等时序状态**自本节起由本节取代**（原文保留、append-only）。
> 执行链证据：`PROJECT-QTTS/03-defect-cards.md` r5-a…r5-d 各实施记录。

### 9.1 现役（终定，自 r5-b 起）

| 项 | 值 |
|---|---|
| 现役内置模型 | `Qwen3-0.6B-Q4_K_M.gguf` |
| 大小 | 396,705,472 B（378MiB） |
| sha256 | `ac2d97712095a558e31573f62f466a3f9d93990898b0ec79d7c974c1780d524a` |
| 来源 | unsloth/Qwen3-0.6B-GGUF（ModelScope 直达） |
| 许可 | Apache-2.0（Qwen3 原许可） |
| 装配链 | `models/llm/archive/…`（打包源体）→ package-models.sh → `assets/install/llm/…` → ADR-013 首装自解压至 files/models/llm（r5-b 实测复制窗口 1.5-1.8s） |
| 三体一致 | archive 装配源体 = assets/install 内置体 = 设备 files 体（r5-b sha 同体实证） |
| 附属开关 | `promptStyleFor→"qwen"`、`NO_THINK`=（前驱 Qwen3）、ThinkStripper token 层剥除、`NO_PREFIX_REUSE=false` |
| 回滚依据 | `fetch-models.sh` llm 组尾退役回滚注释（ms_get 一键命令；Qwen3 现役条目本身在组内） |
| bench 现役体 | `models/llm/bench/Qwen3-0.6B-Q8_0.gguf`（Q8_0 备胎体，r5-d 裁决保留） |

### 9.2 已退役档案（2026-10-22 本地删除；先登记后删除）

| 档案 | 大小 (B) | sha256 前缀 | 来源仓 | 许可 |
|---|---|---|---|---|
| `models/llm/LFM2.5-230M-Q4_0.gguf`（含 `.done` 标记） | 149,080,928 | `430fbec5` | LiquidAI/LFM2.5-230M-GGUF（ModelScope 官方，07 会话 C §1） | LFM 开放许可（GGUF 元数据 "other"） |
| `models/llm/archive/qwen2.5-0.5b-instruct-q4_0.gguf` | 428,730,208 | `7671c0c3` | unsloth 转换系（ModelScope 直达） | Apache-2.0 |
| `models/llm/archive/qwen2.5-0.5b-instruct-q4_k_m.gguf` | 491,400,032 | `74a4da8c` | Qwen/Qwen2.5-0.5B-Instruct-GGUF（ModelScope 官方；git fetch 脚本史 3 代同源：29ee28b/568b747/a6c981c） | Apache-2.0 |

- 退役缘由：qwen2.5 准确率过低（用户明确要求，R-LLM-01 立项缘由；07 §1 归因链）；
  LFM2.5 质量/形态问题（会话 C 横评 + AGENTS 角色卡历次登记）经 r5 二批裁决①翻转。
- 删除顺序：本节先行落档 → `rm` → 复核 `ls` 留证（03 卡 r5-d 节）。
- 用户设备 `/sdcard/Download/Models/` 下五件外部 GGUF **全体未触**（用户面 ≠ 仓库面）。

### 9.3 本地档案保留登记（未在本次删除点名范围）

| 档案 | 大小 (B) | sha256 前缀 | 状态 |
|---|---|---|---|
| `archive/gemma-4-E2B-it-Q4_0.gguf` | 3,041,378,400 | `31d3a3c6` | **保留**（r5-d 裁决②：不在用户明确删除范围；历史档案待 ARCH 另批处置；apache-2.0，gemma4 架构 b11681 支持） |
| `archive/Qwen3-0.6B-Q4_K_M.gguf` | 396,705,472 | `ac2d9771` | **现役装配源体，勿删** |
| `bench/Llama-3.2-1B-IQ4_XS.gguf` | 743,141,504 | `69e85c87` | 历史 bench 档案保留（07 §3 弃用判定的证据留体） |
| `bench/LFM2-350M-Q8_0.gguf` | 379,214,784 | `b7bfeab6` | 历史 bench 档案保留（LFM2 err=4/`inconsistent sequence positions` 签名证据留体） |
| `bench/LFM2-1.2B-Q4_K_M.gguf` | 730,893,248 | `55175400` | 同上 |
| `bench/Qwen3-0.6B-Q8_0.gguf` | 639,446,688 | `9465e63a` | 现役 Q8_0 备胎 bench 体（r5-d 裁决③保留） |

### 9.4 现役基线移交

单实例口径现役基线（冷启/预热/prefill/生成/冒烟/selftest 分布/PSS/Threads/underrun/GC）
落 `PROJECT-QTTS/04-perf-baseline.md` §7（r5-c 复证轮数据定装）；convinject 双实例窗口
（1,970,033KB / 47 线程）不纳入基线，仅作 r2 双实例隐患实证。

### 9.5 门禁

- G-00-001 静态扫描退役名命中：`qwen2.5|LFM2.5` 可执行面 = 0（r5-b/r5-d 两轮复核）；
  `lfm2` 剩余命中 = fetch-models.sh 回滚注释 1 处（裁决⑤唯一恢复依据，保留）。
- 构建：r5-d 档案删除后 `:app:assembleDebug` PASS（见 03 卡 r5-d 节）。
