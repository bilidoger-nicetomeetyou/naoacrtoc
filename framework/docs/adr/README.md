# ADR 索引 — naoacrtoc

状态图例：`DRAFT`（待决策）→ `ACCEPTED`（已双签，进入冻结面）→ `SUPERSEDED`（被新 ADR 取代，**不得删除**）。

**ACCEPTED 的 ADR 进入冻结面**：修改必须新增 ADR 替代，并将原 ADR 标 `SUPERSEDED`，
不得直接编辑其决策段。签署记录见各文件末尾。

## 已签署（ACCEPTED）

| ADR | 标题 | 冻结面 | 签署 | 主要门禁 |
|---|---|---|---|---|
| [ADR-001](ADR-001-悬浮窗与前台服务模型.md) | 悬浮窗 + microphone 前台服务 | F-01, F-03 | ARCH ✔ SEC ✔ | G-02 |
| [ADR-002](ADR-002-推理线程模型.md) | 推理线程模型与线程亲和 | F-04 | ARCH ✔ SEC ✔ | G-01 |
| [ADR-003](ADR-003-llamacpp-自编译.md) | llama.cpp 自编译与 KleidiAI | F-05 | ARCH ✔ SEC ✔ | G-00 |
| [ADR-004](ADR-004-sherpaonnx-预编译.md) | sherpa-onnx 采用官方预编译 AAR | F-06 | ARCH ✔ SEC ✔ | G-00 |
| [ADR-005](ADR-005-模型源分层.md) | 模型源分层与 HF 禁用 | F-07 | ARCH ✔ SEC ✔ | G-00 |
| [ADR-006](ADR-006-禁用系统语音引擎.md) | 禁用系统 TTS/ASR | **F-02** | ARCH ✔ SEC ✔ | G-00 |
| [ADR-007](ADR-007-语种路由与模型切换.md) | 语种路由与模型热切换 | F-08 | ARCH ✔ SEC ✔ | G-04 |
| [ADR-010](ADR-010-引擎选型按实测RTF.md) | 引擎选型按实测 RTF、线程数按实测拐点 | F-09, F-10 | ARCH ✔ SEC ✔ | G-06 |
| [ADR-011](ADR-011-延迟优化优先于模型升级.md) | 延迟优化优先于模型升级 + 质量量化方法 | F-11, F-12 | ARCH ✔ SEC ✔ | G-07 |
| [ADR-012](ADR-012-prefill与生成分离优化.md) | prefill 与生成分离优化、KV 前缀缓存复用 | F-13, F-14 | ARCH ✔ SEC ✔ | G-08 |
| [ADR-014](ADR-014-llamacpp-b11681-gemma4.md) | llama.cpp b6999→b11681 升级与 G-10 记录 | F-05 | ARCH ✔ SEC ✔ | G-10 |
| [ADR-015](ADR-015-download-models-file-access.md) | 自选模型文件访问（F-03 追加第六项） | **F-03（修订）** | 用户指令 ✔（ARCH/SEC 归档复核待） | G-05-004 |
| [ADR-022](ADR-022-模型后置下载与APK去权重化.md) | 模型后置下载与 APK 去权重化 | **F-03 / F-06 / F-07（修订）** | 用户直授 ✔（ARCH/SEC 复签 2026-12-12） | G-00-005, G-04-004, G-04-005 |

> **ADR-005 部分被 ADR-022 修订**：F-07 运行期默认源改为 `hf-mirror.com`；
> 构建期禁用 HuggingFace、来源记录与 SHA-256 校验继续有效。
> **ADR-013 被 ADR-022 取代**：正式 APK 不再内置 ASR/TTS/LLM 权重。
> **ADR-022 将 F-03 权限集合更新为 8 项 allowlist**：`INTERNET` 仅用于用户主动
> 模型下载，HTTPS-only；其余 7 项不变。

> **ADR-010 部分取代 ADR-002 / ADR-004**：
> 引擎优先级由「质量最优」改为「实测 RTF 达标」，LLM 线程默认值由 2 改为 4。
> 原 ADR 的其余条款继续有效。

## 待决策（DRAFT）

| ADR | 标题 | 阻塞原因 | ARCH 建议 |
|---|---|---|---|
| [ADR-008](ADR-008-打断策略.md) | 语音打断（barge-in）策略 | 需真机验证麦克风与 TTS 混音行为 | 建议 ACCEPT + 分级实现 |
| [ADR-009](ADR-009-模型分发与校验.md) | 模型仓下载器与完整性校验 | 需确定多源策略与降级 | 建议 ACCEPT |

## 预留编号

| 编号 | 主题 | 触发时机 |
|---|---|---|
| ADR-010 | 记忆/上下文持久化策略 | PROJECT-004 前 |
| ADR-011 | 宠物动画资产格式（序列帧/Lottie/程序化） | PROJECT-003 前 |
| ADR-012 | 预留给现有编号 | — |
| [ADR-013](ADR-013-模型随包分发与自解压自愈.md) | 模型随 APK 分发与自解压自愈（追溯补写） | SUPERSEDED（ADR-022） |
| [ADR-014](ADR-014-llamacpp-b11681-gemma4.md) | llama.cpp b6999→b11681（gemma4 运行时） | 2026-10-20 ACCEPTED，见文档 |
| [ADR-015](ADR-015-download-models-file-access.md) | 自选模型文件访问权限（F-03 第六项→SAF 主路径） | 2026-10-20 ACCEPTED，见文档 |
| [ADR-016](ADR-016-语音引擎可解释路由表.md) | 语音引擎可解释路由表（判据×能力×音色；含 DIRS 递归解压修订） | 2026-10-23 ACCEPTED，见文档 |
| [ADR-017](ADR-017-路由中枢与三大高性能缓存.md) | 路由中枢与三大高性能缓存（AppRouter/RouteTable/AudioRingBuffer/BoundedHistory——全链路由化） | 2026-10-23 ACCEPTED，见文档 |
| [ADR-018](ADR-018-通道唯一化与单例双缓存.md) | 通道唯一化与单例双缓存（RouterEvent 控制面三请求事件；VoiceCache/TextCache 单例；零复制三边界例外声明） | 2026-10-23 ACCEPTED，见文档 |
| [ADR-019](ADR-019-TTS档位单档化与VITS退役.md) | TTS 档位单档化（Kokoro 升唯一必备档；VITS aishell3 打包退役 -209MB；探针 VITS 激励面显式退役） | 2026-10-23 **DRAFT 待签**（用户直授，SEC/QA 复签注记），见文档 |
| [ADR-020](ADR-020-TTS音质候选档与实测选型.md) | TTS 音质候选档与实测选型（Kokoro fp16 转换工序 / MeloTTS zh-en 候选；F-09 条款四 RTF+CER 硬门；默认档不动零行为变化） | 2026-10-23 **DRAFT 待真机实测回填**，见文档 |
| [ADR-021](ADR-021-两条架构纪律星型与链式.md) | **两条架构纪律**（第一纪律·星型拓扑＝模块零直连只连路由 F-15；第二纪律·链式相位＝相位序固定跳变经路由 F-16；G-00-007 隔离断言） | 2026-10-23 **DRAFT**（用户直授：任务开卡前必读，不得违反），见文档 |
| [ADR-022](ADR-022-模型后置下载与APK去权重化.md) | 模型后置下载与 APK 去权重化（F-06/F-07 修订；正式包不内置权重） | 2026-12-10 用户直授，ARCH/SEC 复签待，见文档 |

## 通用约定

- 每篇 ADR 结构固定为：**背景 / 决策（冻结条款）/ 理由 / 替代方案（被拒及原因）/ 影响 / 冻结与验证 / 关联**。
- 每篇 ADR 的「被拒替代方案」必须包含至少一条**安全捷径方案**并说明为何拒绝。
- ADR 不写实现细节，只写不可变语义。实现选择留给任务卡。
- 签署记录含 ARCH + SEC 双签；SEC 审查证据引用具体门禁编号与断言数。