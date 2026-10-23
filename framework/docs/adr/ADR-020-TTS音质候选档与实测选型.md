# ADR-020：TTS 音质候选档与实测选型（Kokoro fp16 / MeloTTS zh-en）

- 状态：**DRAFT（用户直授 2026-10-23「把 Kokoro 音质全部升级一个量级」；**
  **晋升默认档必须以真机 RTF+CER 双量表实测回填后方可签署——F-09 条款四硬门）**
- 日期：2026-10-23
- 关联：ADR-010（F-09 方法学条款三/四延续有效；条款一/二已被 ADR-019 取代）、
  ADR-019（TTS 单档化——本 ADR 不推翻「唯一 TTS 档」决策，候选含「档内升级」与「档位替换」两条路径）、
  F-08（选型报告必须同时给出 RTF 与 CER；RTF≥2.0 或中文 CER≥0.5 不得进默认档）、
  r7 int8 NaN 诊断先例（输出损坏必须可判别）
- 需求卡：用户直授（会话 Q21）

## 背景（Context）

1. 现役默认 TTS = `tts/kokoro-multi-lang-v1_1` **model.int8.onnx（114MB 量化版）**：
   r7 时代为绕开 fp32 RTF 7.66（骁龙835）引入 int8；量化噪声是现役音质天花板的主要来源。
2. 用户目标「音质升一量级」的硬约束：骁龙835（一加5T）无法实时跑 fp32（历史实测 RTF 7.66）；
   F-09 条款三规定 RTF≥2.0 禁默认档 → **「升级」只能在 fp16/更高效架构 + int8 候选内实测裁决**，
   不存在「无代价直接换 fp32」路径。
3. 公开摂（k2-fsa sherpa-onnx releases）Kokoro v1_1 **无 fp16 官方产物**（只有 fp32/int8）；
   fp16 需构建侧完成 weights-only 转换——此前唯一缺口。
4. 公开池存在 **MeloTTS zh-en 双语档**（`vits-melo-tts-zh_en`：fp32 170MB + 自带 int8 133MB，
   tokens+jieba dict 直通、无独立 lexicon、FST 四件、单一女声 sid=0 双语）——同类可实测替代候选。

## 决策（Decision，预告性——晋升以实测回填为准）

1. **候选准入 & 隔离**：候选资产仅入**构建侧 `models/tts/` 与设备 files 探针面**；
   默认档、`ModelInstaller.REQUIRED`、打包 assets **一律不变**。
   候选名单：
   - 候选 A：`kokoro-multi-lang-v1_1-fp16/`（fp32 → fp16 weights-only，产物命名 `model.onnx`
     → 生产装载器二选一序直接命中，引擎代码零改）；
   - 候选 B：`vits-melo-tts-zh_en/` fp32（model.onnx 170MB）；
   - 候选 B′：`vits-melo-tts-zh_en/` int8（model.int8.onnx 133MB——骁龙835 现实入选面）。
2. **转换工序**：`tools/convert-kokoro-fp16.py`——`keep_io_types=True` +
   数值敏感算子（LayerNorm/Softmax 族）留 fp32 计算（mixed-precision），
   显式防「静默 NaN」回归（r7 诊断先例）。
3. **探针扩展（F-08 双量表）**：
   - `TtsBench` 新增 3 分支（A/B/B′，资产失格自动跳过）→ RTF 实测；
   - `TtsQuality` 新增 2 分支（A、B 族 int8 优先镜像装载序）→ ASR 回环 CER 实测。
4. **选型门（晋升硬条件，全部满足才可晋升）**：
   - RTF < 2.0（F-09 条款三）且 **相对现役 int8 的首音频延迟不劣化**；
   - 中文 CER ≤ 现役 int8 基线（不劣化 pronounceability；回环语料同源）；
   - 包体增量在可接受预算内（候选 A 模型 +44MB；候选 B′ 打包约 +19MB——以实测 Packages 校准）；
   - 听感抽检由用户确认（CER 是下界代理，非听感全权代表）。
5. **晋升执行面（实测通过后另行落地）**：
   - 候选 A 中选：assets 打包面替换 model 文件 + `REQUIRED` 路径切换——ADR-019 其余决策不动；
   - 候选 B/B′ 中选：新增 Melo 装载器 + REQUIRED 切换 + SpeechRouter 案册登记——
     触碰 ADR-019 论述面（「Kokoro 升唯一必备档」→「候选替换后单档不变、层内换核」），
     须本 ADR 转正时与 ADR-019 批注联动。

## 后果（Consequences）

- 未晋升前零行为变化（默认档不动；探针面新分支失格自动跳过——无静默空转）；
- 晋升后收益：量化噪声消除（候选 A）或多语架构级音质提升（候选 B 族）；
- 风险如实登记：fp16 在无 fp16 指令集的 v8.0 CPU 上经 ORT 模拟执行，
  **RTF 有可能反而劣化**——这正是必须实测的原因（不预设结论）。

## 冻结面影响

- **无 FROZEN 条款变更**：本 ADR 是 F-09 条款四（「新增/换模型必须附 RTF 实测值，否则不得进默认档」）
  与 F-08（RTF+CER 双量表）的执行延伸；
- ADR-019 决策段不被本 ADR 编辑（其状态仍 DRAFT 待签；候选 B 族若中选，二者联动批注在本 ADR 转正时处理）。

## 签署

- 起草：BUILD（用户直授，2026-10-23）。
- 待办：真机 RTF/CER 实测回填 → ARCH/SEC/QA 复签 → 转 ACCEPTED（附实测数据表）。
