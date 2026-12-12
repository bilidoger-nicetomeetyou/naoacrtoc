# 框架边界

> 定义：哪些是不可变的语义（冻结面），哪些是可扩展的实现，什么改动需要走什么流程。

---

## 1. 三层边界

| 层 | 内容 | 变更成本 |
|---|---|---|
| **冻结面** | 架构语义、依赖方向、线程模型、引擎选择、权限集合、模型源策略 | 需 ADR 替代 + 三签 |
| **契约面** | 模块间 Kotlin 接口（`AsrEngine` / `TtsEngine` / `LlamaBridge` 等） | 需 ADR + 双签 |
| **实现面** | 全部具体代码、UI、动画、资源 | 任务卡内自由变更 |

## 2. 冻结面清单（F-01 ~ F-08）

| ID | 冻结内容 | 来源 ADR | 变更方式 |
|---|---|---|---|
| **F-01** | 悬浮窗 + microphone 前台服务为唯一常驻形态；状态机由 Service 持有 | ADR-001 | 新 ADR 替代 |
| **F-02** | 禁止系统 TTS / 系统 ASR；无模型时显式失败，禁止静默回落 | ADR-006 | 新 ADR 替代（需用户确认） |
| **F-03** | 权限集合固定为 8 项 allowlist（含 `INTERNET`，仅用户主动模型下载） | ADR-001 / ADR-015 / ADR-022 | 新 ADR + SEC 复核 |
| **F-04** | 三类推理线程物理分离；禁止主线程 JNI | ADR-002 | 新 ADR 替代 |
| **F-05** | llama.cpp 自编译 + KleidiAI + `GGML_NATIVE=OFF` + ABI 白名单 | ADR-003 | 新 ADR 替代 |
| **F-06** | 语音运行时为 sherpa-onnx 官方 AAR，不自编译；引擎封装在接口后 | ADR-004 | 新 ADR 替代 |
| **F-07** | 模型源四层优先级；构建期禁用 HF；模型必须校验 | ADR-005 | 新 ADR + SEC 复核 |
| **F-08** | 语种以 Profile 建模；ASR 先判定语种；TTS 按输出文本选音色 | ADR-007 | 新 ADR 替代 |

## 3. 依赖方向（不可逆）

```
app  ──▶  core(pipeline, speech, llm)  ──▶  native/  ──▶  third_party/
                                              │
                                         sherpa-onnx AAR（预编译）
```

**禁止的依赖方向**：

- `core` 不得依赖 `app` 或 `pet` 的任何类型。
- `core.speech` 的实现不得直接被 `app` 调用——必须经 `VoicePipeline`。
- `native` 不得反向回调 UI 层，只能经 `Handler` 投递到指定线程。
- 任何模块不得直接引用 `third_party/llama.cpp` 的头文件（只有 `native` 可以）。

## 4. 可扩展点（明确允许变更，不需 ADR）

| 扩展点 | 允许的变更 |
|---|---|
| 新增语种档位 | 在 Profile 配置中新增一项（ADR-007 语义内） |
| 新增模型资产 | 扩充模型仓条目 + 校验值 |
| 动画资产替换 | 实现 `PetRenderer` 接口即可 |
| UI 细节、主题、文案 | 自由变更 |
| 门禁断言的增补 | 只能增补，不得删除已有断言 |

## 5. 变更流程

```
提出变更
  │
  ├─ 只影响实现面 ──────────────▶ 任务卡内直接改
  │
  ├─ 影响契约面（接口签名）──────▶ 需 ADR，双签
  │
  └─ 影响冻结面（F-01..F-08）────▶ 需新 ADR 替代 + ARCH/SEC/QA 三签
                                  原 ADR 标 SUPERSEDED（不删除）
```

**禁止**：在实现变更的提交信息里夹带冻结面变更。

## 6. 关联

`README.md`（基线）、`02-module-grading.md`（模块分级）、
`framework/docs/adr/README.md`（ADR 索引）