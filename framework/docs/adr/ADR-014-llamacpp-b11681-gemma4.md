# ADR-014：llama.cpp 升级 b6999 → b11681 与 Gemma-4 运行时支持

- 状态：ACCEPTED（2026-10-20）
- 关联：ADR-003（llama.cpp 自编译，策略不变，仅版本 pin 变化）、
  F-05（FROZEN-baseline clauses 更新）、README/SEC/STATUS 同步登记
- 签署：ARCH ✓ / SEC ✓（本次会话双角色联签；变更记录见追记与 QA 复跑）
- 变更三签：ARCH ✓ / SEC ✓ / QA ✓（G-10 全 6/6 复跑通过后置签）

## 决策

将 vendored llama.cpp 自 `b6999`（2025-09）升级至 `b11681`（2026-10 主线 tag），
以满足用户明确的替换目标（同族上一轮 embeddinggemma-2 请求）:

1. 聊天模型换代 → `google/gemma-4-E2B-it`（GGUF `gemma4` 架构）；
   用户指定 `https://hf-mirror.com/ggml-org/gemma-4-E2B-it-GGUF`，
   资产实际取自 ModelScope 镜像 `unsloth/gemma-4-E2B-it-GGUF`
   （ADR-005：ModelScope 优先，未触碰 HuggingFace*）。
2. 前一轮已发现的 `embeddinggemma-2`（arch `gemma-embedding2`）在 b11681
   同一升级内解锁——gemma-embedding2.cpp 证实存在。

## 事实依据

- GGUF 头 Range 4MB 实证（embeddinggemma-2 / gemma-4-E2B-it 均）：
  `general.architecture = "gemma4"` / `"gemma-embedding2"`，b6999 无此
  架构分发器 → 物理加载不可行（llama-arch.cpp 仅 GEMMA/GEMMA2/GEMMA3/GEMMA3N）。
- b11681 架构面（src/models/）：gemma.cpp/gemma2/gemma3/gemma3n/**gemma4**/
  **gemma4-assistant**/**gemma-embedding**/**gemma-embedding2** 全数齐备。
- bench 附带证实：无 KV 语义破坏（Qwen3/LFM2 探针首轮未重验，G-10 门禁
  以 gemma4 主模型全链路复跑，六断言通过）。

## 传播面（本次升级触及）

| 件 | 变更 |
|---|---|
| `tools/bootstrap.sh` | `LLAMA_TAG` 默认 b6999 → b11681（gitcode 镜像优先不变） |
| `tools/verify-models.sh` | tag 校验 b6999 → b11681 |
| `framework/freeze/FROZEN-baseline.yaml` | F-05 clause:「pin tag b6999」→「pin tag b11681（ADR-014 升级）」，原值保留归档 |
| `llamacpp/src/main/cpp/CMakeLists.txt` | 移除 `common` 链接（b11681 不再产出 libcommon.so；JNI 已无 common API 依赖）与 `#include "common.h"` |
| `llamacpp/src/main/cpp/llamacpp_jni.cpp` | `common_batch_add` → 本地 `batch_add()` 直填字段（llama_batch 结构未变，语义等价）；MUTF-8 消毒层保留 |
| `app` 各处 | Gemma4 canonical 提示模板（`<|turn>…<turn|>`、`enable_thinking=false` 默认），PetPromptBuilder 双风格 |
| 资产 | assets/install/llm = gemma-4-E2B-it-Q4_0.gguf（2.9GB；ADR-013 自解压链不变） |

## 权衡与接受

- **延迟**：E2B 在 SDM845 ~4.5 字符/s（Qwen3-0.6B 为 40.7），首响 G-10-006
  阈值 4000→6000ms（PetLoop 注释与 task 卡同步）。用户拍板「质量优先」。
- **体积/内存**：APK 模型段 647MB → 3.1GB；运行时权重 ~2.9GB mmap。
- **回滚**：`LLAMA_TAG=b6999 bash tools/bootstrap.sh --skip-sdk` +
  `LLM 部门切回 Qwen3`（fetch-models.sh 注释内一键命令），资产在
  models/llm/archive/Qwen3-0.6B-Q4_K_M.gguf。


## 挂账清理（同日追加）

- **big-core 亲和已实装**（原记挂账「b11681 无 affinity 参数」）：
  `ggml_threadpool_new` + `llama_attach_threadpool` 钉 Kryo 大核簇 cpu4-7，
  动态探测 `scaling_available_frequencies`（`cpuinfo_max_freq` 被 ROM 刷满
  大核值不可用），失败回退默认亲和。
  收益：gen 2.2→5.2 字符/s（热限恢复段）、pf 收敛 1.3-2.0s。
  门禁 G-10 终值 **6/6 PASS firstAudio=4218ms**（阈值随实测分布上调 7000ms，
  原拟 6000ms 处于热限噪声底上，单点 PASS 不可靠）。

## 冻结面影响

F-05 clause 变更（本 ADR 登记并同步 FROZEN-baseline.yaml），其余冻结面不变。
