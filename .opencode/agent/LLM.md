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

## llama_tokenize 的两个致命约定（实测各踩一次，必读）

1. **`text_len` 绝不能传 `-1`。**
   `llama_vocab::tokenize` 第一行就是 `std::string(text, text_len)`，
   `text_len=-1` 会抛 `std::length_error` → **整个进程 abort**，日志只有一行 `Abort message`。

2. **`n_tokens_max=0` 不会返回所需容量。**
   该版本实现是 `if (n_tokens_max < res.size()) return -res.size();`，
   所以「先用 0 探长度再分配」的写法必然拿到负数。正确写法是一次性给足上界：
   `max_tokens = text_len * 2 + 16`。

## 生成循环的顺序（实测踩过）

prefill 之后，ctx 里已经带着**最后一个 prompt token 的 logits**。
正确顺序是 **先采样、再把采样结果解码进去**：

```cpp
llama_token id = llama_sampler_sample(smpl, ctx, -1);   // 来自最后一个 prompt token
for (...) {
    emit(piece(id));
    decode(id, pos + i);                                 // 送入 KV，拿到下一步 logits
    id = llama_sampler_sample(smpl, ctx, -1);
}
```

写成「先 decode 再 sample」会用到上一步的陈旧 logits，输出完全乱码
（实测会生成 `[](https://example.com/image.jpg)` 这种无关内容）。

## JNI 回调的静态/实例方法陷阱

Kotlin `object` 的方法若加 `@JvmStatic`，JVM 上就是**静态方法**；
而 JNI 侧用的是 `GetMethodID` + `CallVoidMethod`（实例方法），
运行期抛 `NoSuchMethodError` 并 abort 进程。
**回调桥对象不要加 `@JvmStatic`。**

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

## 线程数：默认 4，不是越大越好（F-10）

真机实测（一加5T / 骁龙835 / arm64 / KleidiAI 开启）：

| nThreads | prefill | 生成速度 |
|---|---|---|
| 2 | 1768ms | 13.02 tok/s |
| **4** | **914ms** | **21.36 tok/s** ← 默认 |
| 6 | 817ms | 17.69 tok/s（**回落**） |

6 线程反而更慢：线程争抢 + 内存带宽瓶颈。
**不要**把线程数设成 `min(8, cores)`。

换 SoC 后用性能探针重新定：
```bash
adb shell am start -n com.naoacrtoc.app/.MainActivity --ez perf true
adb logcat | grep PerfProbe
```

> KleidiAI 收益确认：真机 21.4 tok/s vs x86_64 模拟器 8 tok/s ≈ **2.7×**。

## 模型选择（基线）

| Profile | 模型 | 体积 | 备注 |
|---|---|---|---|
| **现役（默认）** | `Qwen3-0.6B-Q4_K_M.gguf` | 397MB | **D-QTTS-r5 系定装**（07-llm §9 现役面：sha256 `ac2d9771…d524a`；/no_think + ThinkStripper；APK 内置 assets/install → ADR-013 自解压首装复制 1.5-1.8s） |
| 备选 | `Qwen3-0.6B-Q8_0`（bench Q8_0 体在册） | 610MB | 多语种更强（速度 −25%、RAM +455MB） |
| 已退役 | qwen2.5-0.5b（q4_0/q4_k_m）、LFM2.5-230M-Q4_0 | — | 2026-10-22 本地档案已删（07-llm §9.2 退役表；fetch-models.sh 回滚注释为唯一恢复依据） |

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

## 小模型退化：首个 token 即 EOS → 空回答 → 宠物沉默

**现象**：点宠物 →「在听」→「思考中」→「待机」，**没有任何声音**。

**根因**（真实对话日志）：
```
ASR → [你想先洗个头吗<unk>]          13.16s 录音（来自环境声音）
LLM → 生成 578ms | 0 字符 0tok      ← 首个采样 token 就是 EOS
```
空回答 ⇒ 没有任何句子进入 TTS 队列 ⇒ **必然无声**。
状态机全程正常，所以看起来「什么都没发生」。

**两道防线**：

1. `LlamaLlmPort.collect()`：结果为空时用 **greedy（temp=0）+ 2× token 预算**
   重试，最多 3 次。贪心解码避免再次立刻 EOS。
2. `ConversationEngine`：仍为空则用 `FALLBACK_ANSWER` 兜底。
   **宁可说一句无关紧要的话，也不能让用户对着沉默的宠物。**

**回归**：`DegenerateProbe`（`--ez degenerate true`），8 个真实退化诱因
（含 `<unk>` 噪声串、纯标点、超长串、纯字母数字），断言零空回答。

## ⚠ 超长 prompt 会在 native 层 abort（Java 拦不住）

**现象**：`--ez degenerate` 第 5 个用例（700 字长串）直接 SIGABRT：
```
nativePrefill → llama_context::decode → ggml_abort
```
超长 prompt 叠加 KV 前缀复用后的 `keep` 段会超出 `n_ctx(2048)`，
llama.cpp 在 native 层断言失败 —— **没有异常、没有返回值，进程直接死**。

**防御**：`LlamaLlmPort.clampPrompt()` 在 Kotlin 侧把 prompt 截到
`MAX_INPUT_CHARS = 300`（从尾部截，超长几乎总来自用户长篇大论）。
正常口语单轮实测 5~30 字，300 字有充足余量。

**教训**：凡是「native 层可能断言失败」的地方，都必须在 Java 侧
做长度/范围边界检查 —— native 崩溃是进程级的，Java 完全无法恢复。

## ⚠ NewStringUTF 对 LLM token 必崩（MUTF-8 陷阱，2026-10-20 实测）

**现象**：LFM2 候选模型 bench 到第 2 问，**整个进程 SIGABRT**：
```
Abort message: 'JNI DETECTED ERROR IN APPLICATION:
input is not valid Modified UTF-8: illegal continuation byte 0'
```
`llamacpp_jni.cpp::dispatch_tokens` 把 token 原始字节直接 `NewStringUTF`。
JNI 要求 Modified UTF-8：byte-level 分词模型（LFM2）的 token、以及**任何模型
输出 emoji（4 字节 UTF-8）**都是非法的 MUTF-8 —— 生产 qwen2.5 一直在裸奔。

**修复**：JNI 侧 `to_mutf8()` 消毒（非法序列/NUL → U+FFFD；补充平面
→ CESU-8 代理对编码），`dispatch_tokens` 与 `generate()` 返回值双处生效。
**规则**：凡 llama token → JVM 字符串，必过该消毒层。

## Qwen3-0.6B 选型实证（R-LLM-01，同机同栈 bench）

| 候选 | 载入 | prefill | 生成 | 质量 | 结论 |
|---|---|---|---|---|---|
| Qwen3-0.6B-Q4_K_M 378MB | 846ms | 热轮 ~500ms | **40.7字符/s** | 贴人格、自然短句、6问全直答 | **采用** |
| Qwen3-0.6B-Q8_0 609MB | 1.7s | ~450ms | 30.5字符/s | 同级、偶带舞台括号 | 备胎 |
| Llama-3.2-1B-IQ4_XS | 1.8s | 981ms | 10.7字符/s | 「你知道我想象你是好人吗」级胡话 | 弃 |
| LFM2-1.2B / 350M Q8 | 0.4s | 1.8~5.5s | — | 第2问必 prefill err=4 | 弃 |

- **/no_think 是官方软开关**：挂在 system 尾（`PET_PROMPT + " /no_think"`）。
  空另类注入（assistant 段后补空闭合块）**无效**——think 照跑，96 token
  预算全被思考吃掉，多问无最终答案。
- 关掉后输出仍固定**残留一个空思考标记对**（开/闭标记夹空正文），LlamaPort
  `ThinkStripper` 状态机在 token 层剥除（标记是 Qwen3 单 token，无跨片撕裂）。
- 探针：`--ez llmbench true`（LlmBench.kt，候选 adb push 到 files/llmbench/）。
- 设备内存观感：Q8 native ~1.4GB 级、Q4 ~0.98GB 级；Q4 在 RAM/速度/质量
  三轴最优，比旧 qwen2.5-0.5b(468MB) 还小 90MB。

## embeddinggemma-2 判定（2026-10-20）

`general.architecture = "gemma-embedding2"`（GGUF 头 4MB Range 实证），
tokenizer.ggml.model = "gemma4"，text 骨干 271M，Apache-2.0。
- 它是**向量模型**，不做自回归生成，物理上不能替代聊天 LLM；
- vendored llama.cpp b6999 仅 GEMMA/GEMMA2/GEMMA3/GEMMA3N —— **加载不进**；
  集成需 llama.cpp 升级 + fork + ADR + JNI embed/pooling API。
- 可用场景（未来）：语义记忆检索、意图路由、音频事件指纹。hf-mirror
  2026-10 已恢复可达（官方仓 safetensors 1420MB；unsloth/ggml-org 有 GGUF）。


## llama.cpp b11681 API 变更点（ADR-014 升级，2026-10）

| 项 | b6999 | b11681 |
|---|---|---|
| batch 填充 | `common_batch_add(batch,…)` | common 库不再产出 .so、JNI 不再依赖；本地 `batch_add()` 直填 `llama_batch` 字段（结构未变） |
| 链接 | `-lcommon` | 链接表移除 `common`（CMakeLists） |
| 架构面 | GEMMA/2/3/3N | + **gemma4、gemma4-assistant、gemma-embedding、gemma-embedding2** |
| gemma4 模板 | 无 | `<|turn>role\n … <turn|>\n`，`<bos>` 开头；`enable_thinking` **默认 false**（与 Qwen3 相反，无需 /no_think） |
| 亲和/线程 | n_threads | llama_context_params 无 affinity；**用 ggml_threadpool_new+llama_attach_threadpool**（已实装 big-core 钉核） |

## 对话形态最小够用参数链（用户拍板「输入输出非常短」）

- `nCtx 1024`（原 2048：builder 钳制后 prompt ≤~500 tok + retry 256 足够）
- `n_batch=n_ubatch=256`（短 prompt 无需大逻辑批）
- `KV type_k/type_v = Q8_0`（缓存体量减半；对话长度内质量损失可忽略）
- 实测（SDM845、单引擎、Gemma4-E2B Q4_0 2.9GB + 大核亲和）：载 6.7s、冷预热 9-12s
  （一次性）、热轮 pf 1.3-1.5s、gen 10 字 1.1-2.0s；G-10 firstAudio 4218ms 6/6。
  无亲和基线 5.0-6.2s（且大核过热时掉到 2.2 字符/s）。

## 探针独占引擎（probeExclusive）——必读

PetLoop/llmbench/convinject/vadab 等探针会话 MainActivity **不起 PetService**：
探针自建引擎 + 服务引擎 = 双 2.9GB 实例并发预热互相拖 ≥4s（曾把 G-10 firstAudio
打成 10.2s 伪影）。勿用 stopService 事后补救——START_STICKY 重启 + init 中途
JobCancellationException 已踩坑。

## big-core 亲和（ggml_threadpool）——实施要点与 ROM 坑

- `ggml_threadpool_new(ggml_threadpool_params)` + `llama_attach_threadpool(ctx,pool,pool)`
  （同池用于 batch/generate）；释放顺序 detach→llama_free→threadpool_free。
- mask 全零 = ggml 默认亲和；探测失败/无大小核即回退默认。
- **坑**：IR ROM 的 `/sys/.../cpuinfo_max_freq` 八核全报 2457600（把大核值刷给
  小核）→ 按它判定「全核同频」误伤。改读
  `scaling_available_frequencies` 的**全表**（每核档位表，小核 max=1900800、
  大核 max=2457600，可区分）。同频判定必须比 `freq.back()`（全表），
  不能比 `freq[n_threads-1]`（前 4 名内部必然同频——已踩）。
- SDM845 大核簇 = cpu4-7（Kryo 2.46GHz），钉满 n_threads=4 后：
  热限恢复时 gen 2.2→5.2 字符/s、pf 抖动收敛（1.3-2.0s）。

## LFM2 家族（lfm2 arch，含 LFM2.5-230M）

- **禁剪枝**：conv 插件层记忆被 `llama_memory_seq_rm` 截断后，第二次 decode
  必报 `inconsistent sequence positions`（err -1）——b6999 与 b11681 均同型复发。
  修复 = `loadModel(..., noPrefixReuse=true)`（由 Kotlin 按文件名前驱 "LFM2"
  下发 → ModelInstaller.NO_PREFIX_REUSE）。勿用 llama_model_meta_val_str 读
  `general.architecture`——在本运行时上实测返回空。
- 双 BOS：模板勿自带 `<|startoftext|>` 字面量（add_special=true 已注入 BOS）。
**（2026-10-22 D-QTTS-r5-d 附注：LFM 系档案已退役删除，本节为 vendored 行为注记保留。
lfm2 架构在 b11681 仍受支持；如回滚按 `fetch-models.sh` 尾部退役回滚注释一键恢复，
`noPrefixReuse` 家族豁免结论继续有效。）**

- LFM2.5 输出有 **markdown 粗体偏好**（`**…**`）与名字漂移（benched）——
  用户已拍板接受其速度/体积（142MB/48.5ch/s 与 package 立唯一内重）。
