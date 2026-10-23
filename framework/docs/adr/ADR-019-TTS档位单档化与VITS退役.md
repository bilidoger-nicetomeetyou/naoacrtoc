# ADR-019：TTS 档位单档化（Kokoro 双语必备，VITS aishell3 退役）

- 状态：**DRAFT（用户直授 2026-10-23，BUILD 承接执行；SEC/QA 复签待注，签署齐后转 ACCEPTED）**
- 日期：2026-10-23
- 关联：ADR-010（RTF 选型，被本 ADR 部分取代）、ADR-013（随包分发 REQUIRED 语义，延续）、
  ADR-016（能力声明路由表，数据驱动延续）、F-02（不触及）、D-ASR-01（ASR zh 档先例：同款退役秩序）
- 需求卡：用户直授（会话 Q20）——目的：提升包体/安装空间利用率

## 背景（Context）

1. 打包内嵌模型实测 866 MB，构成：LLM Qwen3 379MB + Kokoro 207MB + **VITS aishell3 209MB** + ASR 73MB。
2. VITS 于现役链路的真实地位：D-ROUTE-01/ADR-016 落地后，TTS 档位走 SpeechRouter
   案册判据（模型文件存在性）——**现役默认命中=Kokoro（zh=47/en=0 sid 线，r9 判据）**；
   VITS 仅存「espeak 判据失格时的回落面」。Kokoro 命中后 VITS **不实例化**——
   删除 VITS 的运行时内存/性能收益实测口径 ≈ 0，收益面=包体与安装空间。
3. ADR-010 的决策段「默认 TTS=VITS aishell3（RTF 0.39）、Kokoro 降为可选档」已被
   演进事实（双语需求 + 路由表）实质取代，但决策段未走替代程序——本 ADR 一并收口。

## 决策（Decision）

1. **打包面退役**：`app/src/main/assets/install/tts/vits-aishell3/` 整目录删除（209MB）。
2. **REQUIRED 清单收口**（ADR-013 枚举语义延续，无决策段变更）：
   - 删 `tts/vits-aishell3/{model.onnx,lexicon.txt,tokens.txt,rule.far,dict/jieba.dict.txt}` 5 项；
   - 删 `DIRS` 中 `tts/vits-aishell3/dict`；
   - **Kokoro flat 单文件 9 项自 OPTIONAL 升 REQUIRED**——缺产出=首启显式失败
     （对齐「无静默回落」纪律：TTS 缺失必须失败可见，不得静默哑音）；
   - Kokoro 目录级资产（dict/、espeak-ng-data/）保留递归解压语义不变。
3. **代码面单档化=数据驱动**：`SherpaVitsTtsEngine` 类与 SpeechRouter 案册候选**保留**
   （资产不在→判据失格→显式日志，探针兼容面与未来档位恢复面免重写）；
   `ConversationEngine` 的 VITS Prefs attach 旁路与 rawTts 流式通道判据不动（对象不在役=天然旁路）。
4. **探针面显式退役**（用户拍板：失能探针不许静默空转）：
   - `PetLoop`/`InjectedConversation`：VITS 自举激励分支 → 资产判据失格时打退役日志并 FAIL，
     指引 canonical 激励（`inject/loop.wav`/外部 wav 参数既有通路；G-10 正式执行吃 canonical 不受影响）；
   - `PerfProbe`/`TtsBench`/`TtsQuality`：VITS 候选分支加资产就绪判据，缺失=退役日志+分支跳过。
5. **构建侧原件归档**：`models/tts/vits-aishell3/` 保留（非打包面；同 `kokoro-v1_0` 退休档先例），
   `tools/fetch-models.sh`/`verify-models.sh` 的 VITS 段改退役注记。
6. **纯瘦身**：不引入等量替代资产。

## 后果（Consequences）

- APK/安装空间 -209 MB（包体 866→657MB，实测断言见执行登记）；
- 运行时内存/性能零变化（VITS 本不在役——如实记录，不做虚报）；
- TTS 回落面消失：espeak 判据负失格时**无垫底**，会话 TTS 装配显式失败（行为语义显式化，
  兑换为「必失败可观测」而非「静默哑音」）；
- 门禁 `G-06-001`（真机 VITS RTF<1.0）标 **RETIRED**（05 卡断言清册注记，历史实测记录保留）；
- 探针 ttquality 的 CER 回环仅剩 Kokoro 档。

## 冻结面影响

- ADR-010 决策段「默认 TTS=VITS/ Kokoro 可选」→ **被本 ADR 取代**（ADR-010 状态行加部分取代注记，决策正文不动）；
- F-02 零触发（全程仍无系统 TTS/ASR 引用，离线链完整）；
- ADR-003/004（llama.cpp 自编译、sherpa AAR 预编译）不触及——sherpa AAR 仍是 TTS/ASR 运行时。

## 签署

- ARCH 草案：BUILD 承接（用户直授执行授权）。
- SEC 复签：待注。 QA 复签：待注。签署齐 → 转 ACCEPTED（状态机 DRAFT → ACCEPTED → SUPERSEDED，永不删除）。
