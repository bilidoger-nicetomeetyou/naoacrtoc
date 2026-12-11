# AGENTS.md — naoacrtoc 桌面宠物（llama.cpp 离线多语语音）

> 本文件是所有参与 Agent 的**强制总纲**。角色专项指令见 `.opencode/agent/<ROLE>.md`。
> 与任何角色指令冲突时，以本文件的冻结面规则为准。

---

## 0. 项目一句话

Android 全局悬浮窗桌面宠物，**完全离线**完成「语音输入 → 小模型推理 → 语音输出」全链路，
支持中英等多语种。**禁止使用系统 TTS / 系统 ASR**（用户设备不具备，冻结约束 F-02）。

---

## 0.5 第一纪律与第二纪律（模块隔离与数据流法——**任何任务开始前必读，不得违反**）

> 冻结条款：**F-15 / F-16**（`framework/freeze/FROZEN-baseline.yaml`）；裁决全文见
> `framework/docs/adr/ADR-021-两条架构纪律星型与链式.md`。
> **任何任务（含小修）开卡前必须复读本节两图两纪律；违反＝门禁失败＋停机回报。**

### 第一纪律 · 星型拓扑（模块隔离法，F-15）

```mermaid
graph TD
    R((路由))
    REC[录音] <--> R
    TXT[文本输入] <--> R
    MA[主界面<br/>设置页 / 对话页] <--> R
    PET[桌宠] <--> R
    FS[文件储存模块] <--> R
    SET[设置] <--> R
    PLAY[多语言语音播放] <--> R
    ASRM[多语言语音识别] <--> R
    LLM[LLM] <--> R
    VAD[VAD] <--> R
    AC[高性能架构语音缓存] <--> R
    TC[高性能架构文本缓存] <--> R
    RT[高性能架构路由表] <--> R
```

1. 模块对模块的引用**只许指向路由**（或路由暴露的契约接口）；模块间**零直连**。
2. **修改/升级触达面 ⊆ {目标模块， 路由契约面（任务卡显式声明）， 对应探针面}**——
   跨模块散弹式修改禁止；确需跨模块 → 新 ADR 特批，不得顺手改。
3. 任务卡必须声明「触达模块清单」；QA 按 diff 与声明一致核对（断言 G-00-007）。

### 第二纪律 · 链式相位（数据流法，F-16）

```mermaid
graph LR
    UI[对话页/桌宠] --> R1{{路由}} --> REC[录音] --> R2{{路由}} --> AC[语音缓存] --> R3{{路由}}
    R3 --> ASR[多语言语音识别] --> R4{{路由}} --> VAD[VAD] --> R5{{路由}}
    R5 --> LLM[LLM] --> R6{{路由}} --> OUT[语音播放 / 对话页显示]
```

1. 相位序**固定**：UI→路由→录音→路由→语音缓存→路由→识别/VAD→路由→LLM→路由→播放/显示。
2. 相位跳变**必须经路由**；路由表是唯一拓扑事实源，**禁止模块私设旁路**。
3. 三大高性能缓存（语音/文本/路由表）为共享基础面：只经路由访问，禁被模块直改。

---

## 1. 角色

| 角色 | 文件 | 职责 |
|---|---|---|
| ARCH | `.opencode/agent/ARCH.md` | 架构、ADR、任务卡、冻结面维护 |
| BUILD | `.opencode/agent/BUILD.md` | Gradle/NDK/vendor/依赖源 |
| LLM | `.opencode/agent/LLM.md` | llama.cpp JNI、推理门面、模型管理 |
| VOICE | `.opencode/agent/VOICE.md` | ASR/TTS/VAD、语音管道编排 |
| PET | `.opencode/agent/PET.md` | 悬浮窗、动画状态机、权限链 |
| SEC | `.opencode/agent/SEC.md` | 权限、隐私、供应链安全审计 |
| QA | `.opencode/agent/QA.md` | 门禁执行与断言计数 |

Agent 接到任务时：**先读本文件 → 再读自己的角色文件 → 再读任务卡**。

---

## 2. 冻结面规则（最高优先级）

状态机：`DRAFT` → `ACCEPTED` → `SUPERSEDED`（**永不删除**）。

1. **ACCEPTED 的 ADR 不可直接编辑决策段**。变更必须：新建 ADR 替代 → 原 ADR 标 `SUPERSEDED` → 更新 `framework/docs/adr/README.md` 索引。
2. **冻结标识 `F-xx`** 定义在 `framework/freeze/FROZEN-*.yaml`，被 ADR 引用后即受保护。
3. 任何触及冻结面的改动，必须在任务卡中显式列出「冻结面影响」段落；为空则声明 `冻结面影响：无`。
4. 签署：ADR 需 `ARCH` + `SEC` 双签；变更需 `ARCH` + `SEC` + `QA` 三签。

---

## 3. 门禁语法

- 门禁编号 `G-<里程碑>-<序号>`，断言编号 `G-<里程碑>-<序号>-<三位数>`。
- 每条断言必须**机械可测**，写明执行命令与预期。
- 交付时在任务卡 `05-risk-and-gates.md` 记录：**实测断言数 / 通过数 / 注入自检捕获数**。
- 未实测的断言一律标 `NOT_RUN`，禁止标 PASS。
- 门禁失败 = 任务卡不得置 `DELIVERED`。

---

## 4. 构建命令白名单

```bash
# 首次环境准备（免 sudo）
bash tools/bootstrap.sh            # SDK 组件 + vendor llama.cpp
bash tools/fetch-models.sh all     # 仅本地探针/离线测试需要

# 构建（正式包不内置权重；首启从 hf-mirror.com 下载 base 包）
bash tools/gradlew.sh :app:assembleFullDebug
bash tools/gradlew.sh :app:assembleLiteDebug
bash tools/gradlew.sh :app:assembleFullRelease
bash tools/gradlew.sh :app:assembleLiteRelease

# 可选：离线/内置模型特殊构建（非正式发布路径，见 ADR-022）
# bash tools/package-models.sh --full   # 或 --lite
```

**门禁承载（r8 校准，原「`./gradlew gates`」注记：该任务从未注册，已退役表述）**
门禁断言不由 Gradle 任务执行；现役承载 = **探针留证**（PetLoop `PETLOOP_DONE` G-10 族、
DebugIntents 各探针、selftest）+ **构建级留证**（A6 revert 试 / A7 白名单）→ 实测数据记入
任务卡 `05-risk-and-gates.md`（实测断言数 / 通过数 / 注入自检捕获数），见 §3 门禁语法。

**禁止事项（违反即门禁 G-00-001 失败）**

| # | 禁止 | 原因 |
|---|---|---|
| 1 | 手工编辑 `build/`、`.cxx/` 下任何文件 | 构建产物，下次构建即丢失 |
| 2 | 直接改 `third_party/llama.cpp/` | vendored 源码，改动会被覆盖；需改动必须走 fork + ADR |
| 3 | 在主线程调用任何 JNI / 推理接口 | ANR，见 ADR-002 |
| 4 | 引入系统 `TextToSpeech` / `SpeechRecognizer` | 违反冻结面 F-02 |
| 5 | 把 HuggingFace 写进构建期依赖 | 本机不可达，见 ADR-005 |
| 6 | 提交 `models/`、`*.gguf`、`*.onnx` 到 Git | 体积与许可 |
| 7 | 跳过门禁实测记录（探针留证 + `05-risk-and-gates.md`）直接宣称完成 | 门禁是交付前提；`gates` Gradle 任务不存在（r8 校准，已退役表述）——不得以「跑过 gates」为由宣称 |

**操作纪律（r9 事故教训入库，裁决十八 二-3 / 十九 二-3）**

- **停机纪律**：任何工具脚本/实施编排的子命令非零退出，即停机回报；**禁止**跳步执行后续子命令。
- **资产备份**：替换/覆盖生产资产（设备侧或工作树）前，备份（`.bak`）必须先成功完成并校验一致；
  备份失败不得继续替换；**严禁**伪造备份、回造已丢失资产。
- 现役参照实现：`tools/fetch-inject.sh`（swap fail-fast 前置校验）。

---

## 5. 技术栈红线

| 项 | 冻结取值 | 依据 |
|---|---|---|
| Gradle | 9.6.0 | 已实测 |
| AGP | 9.4.1 | 已实测；**禁用** `org.jetbrains.kotlin.android` 插件（AGP 9 内置 Kotlin） |
| compileSdk / targetSdk | 36 | |
| minSdk | 26 | 悬浮窗 + 现代音频栈下限 |
| JDK | 26 | 已实测 |
| NDK | 29.x（KleidiAI 需 27+） | ADR-003 |
| CMake | 3.31.6（SDK 版） | llama.cpp 要求 |
| ABI | `arm64-v8a`, `x86_64` | 模拟器可测 + 真机覆盖 |
| 推理 | llama.cpp 自编译 | ADR-003 |
| 语音 | sherpa-onnx 1.13.8 官方 AAR | ADR-004 |
| 架构 | 单 Activity + Compose + 前台服务 | ADR-001 |

---

## 6. 提交与进度

- 分支：`main` 受保护，功能分支 `feat/<任务卡号>-<短名>`。
- 提交信息：`<类型>(<模块>): <摘要> [G-xx]`。
- 每次交付更新 `framework/STATUS.yaml`（见 §7）。
- **禁止**在提交中夹带与任务卡无关的改动（冻结面变更必须单独提交并带 ADR 号）。

---

## 7. 交付物清单（每个任务卡）

```
framework/docs/PROJECT-XXX/
├── README.md              # 执行摘要 + 状态表 + 门禁实测数
├── 01-*.md ... NN-*.md    # 主题文档
├── 05-risk-and-gates.md   # 风险登记册 + 门禁实测
└── 06-*.md                # 文件树/变更清单
```

外加：`framework/STATUS.yaml`（全局进度）、ADR 变更（若有）、`.opencode/agent/` 指令更新（若流程变化）。

---

## 8. 环境事实（Agent 必读，避免重复踩坑）

- **无 sudo 需要**：`/dev/kvm` ACL 已开放；用户属 `plugdev`。
- **GitHub Releases 直连可用但单流限速约 60KB/s**，需 `tools/fetch.sh`（8 路 Range 并发）。
- **HuggingFace 全通道不可达**（hf-mirror / aifasthub / github.akams.cn 均失败）。
- **ModelScope 可达且 14MB/s**，是首选模型源。
- **git clone github.com 可用**（`git ls-remote` 已验证）。
- 无真机：`adb devices` 为空，性能结论必须标注「待真机」。

---

## 9. 冲突升级

发现本文件与代码/文档矛盾时：**以代码实测为准**，立即开缺陷卡，
由 ARCH 裁决是否修订本文件；**禁止**默默按自己理解改代码。