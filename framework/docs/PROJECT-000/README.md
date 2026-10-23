# PROJECT-000 — 架构基线

| 项 | 值 |
|---|---|
| 项目 | PROJECT-000 |
| 角色 | ARCH（总架构 Agent） |
| 日期 | 2026-10-17 |
| 状态 | **DELIVERED**（基线冻结） |
| 门禁实测 | 见 `05-risk-and-gates.md` |
| 已签署 ADR | ADR-001 ~ ADR-007（ACCEPTED） |
| 冻结面 | F-01 ~ F-08 |

---

## 1. 执行摘要

本阶段完成三件事：

**① 确立产品形态与硬约束。**
桌面宠物以 `TYPE_APPLICATION_OVERLAY` 悬浮窗 + microphone 前台服务常驻（ADR-001）。
用户明确否决系统 TTS/ASR，冻结为 F-02：语音能力必须全部由随应用分发的神经模型提供，
且**不允许静默回落到系统引擎**（ADR-006）。

**② 把"模型资产不可达"从风险降级为已解决。**
初判 HuggingFace 不可达将导致神经语音栈无法落地。实测推翻了这一判断：

| 通道 | 初判 | 实测结论 |
|---|---|---|
| HuggingFace 系 | 阻断 | **确认为阻断**（hf-mirror / aifasthub / akams 全失败） |
| github.com git 协议 | 阻断 | **可用**（`git ls-remote` 通过） |
| GitHub Releases 资产 | 阻断 | **可用但限速**（单流 ~60KB/s，8 路并发 ~300KB/s） |
| ModelScope | 未知 | **可用且 14MB/s**，且镜像了 sherpa-onnx 模型 |

因此语音栈选定 sherpa-onnx **官方预编译 AAR**（省掉一套 NDK 编译），
模型全部从 ModelScope / GitHub Releases 获取（ADR-004、ADR-005）。

**③ 收敛原生编译面。**
全部原生编译只保留 llama.cpp 一个仓库；sherpa-onnx 与 ONNX Runtime 均走预编译产物。
这把原生构建的失败面从 3 个仓库收敛到 1 个（ADR-003、ADR-004）。

---

## 2. 架构概览

```
┌─────────────────────────────────────────────────────────┐
│ Activity (Compose)  设置 / 模型仓 / 聊天记录 / 调试台     │
└───────────────────────────┬─────────────────────────────┘
                            │ 状态订阅 (Flow)
┌───────────────────────────▼─────────────────────────────┐
│ PetService (前台服务 · microphone)                       │
│  ├── PetWindow      悬浮窗渲染器（只渲染状态，不持有业务） │
│  ├── PetStateMachine Idle/Listen/Think/Speak             │
│  └── VoicePipeline  语音管道编排（见 03-speech-pipeline）│
└──────┬─────────────────┬──────────────────┬─────────────┘
       │                 │                  │
  ┌────▼─────┐     ┌─────▼──────┐    ┌──────▼───────┐
  │LlamaBridge│     │ AsrEngine  │    │  TtsEngine   │
  │ (JNI)     │     │ (接口)     │    │  (接口)      │
  └────┬─────┘     └─────┬──────┘    └──────┬───────┘
       │                 │                  │
  third_party/      sherpa-onnx AAR    sherpa-onnx AAR
  llama.cpp         （预编译）           （预编译）
```

## 3. 文档索引

| 文档 | 内容 |
|---|---|
| `01-framework-boundary.md` | 框架边界：什么不可变、什么可扩展、如何变更 |
| `02-module-grading.md` | 模块分级与耦合约束 |
| `03-speech-pipeline.md` | 语音管道状态机、流水线、打断语义 |
| `04-task-cards.md` | PROJECT-001 ~ PROJECT-006 任务卡 |
| `05-risk-and-gates.md` | 风险登记册 + 门禁清单与实测结果 |
| `06-repo-layout.md` | 仓库文件树 |
| `07-llm-model-selection.md` | LLM 模型装载与选择（SAF 直通/Qwen3 家族） |
| `08-voice-call-flow.md` | 语音对话完整流程 E2E 手册（启动→听→判→答；路由决策点/三缓存/判读行现场） |

## 4. 冻结面影响

本阶段产出全部为**新增冻结面**（F-01 ~ F-08），未修改任何既有冻结面（新建项目无既有冻结面）。

## 5. 关联

- ADR 索引：`framework/docs/adr/README.md`
- 冻结面定义：`framework/freeze/FROZEN-baseline.yaml`
- 全局进度：`framework/STATUS.yaml`