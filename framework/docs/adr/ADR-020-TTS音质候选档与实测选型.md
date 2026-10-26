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

## 实测回填（第一轮 2026-10-23，一加5T / 骁龙835 / Android 10）

| 候选 | RTF（中文） | RTF（英文） | 回环 CER | 裁决 |
|---|---|---|---|---|
| KOKORO **int8**（在役基线） | （r7-r9 历史线） | — | **0.12** avg（0.00/0.18/0.33/0.10/0.00） | 在役候选 C 的对照锚 |
| KOKORO **fp16**（候选 A） | 不达 | 不达 | — | **工程墙×5**：converter-common keep_io N（Identity_1452 边界 Type Error）/ ort.transformers（Cast 节点重名→张量重定义）/ disable_shape_infer（Resize 子图参数 fp16 非法）/ 全图 fp16 无黑名单（albert attention Cast 边界）/ value_info 剥离重推——全部落于 If·Loop·Resize 混合子图（5 面）类型传播。**且 835 无 fp16 SIMD**：即便转换成功，ORT 逐节点模拟上转，收益大概率 int8 级 RTF——投入产出不受支持，封档（上游公池亦无任何 kokoro fp16 产物＝社区同墙） |
| MELO **fp32**（候选 B） | **11.67 / 10.95 / 11.08**（三轮稳定） | 3.43 → 10.12 | — | **出局**（F-09 条款三：RTF≥2.0 禁默认档） |
| MELO **int8**（候选 B′） | — | — | — | **上游发布残缺**：官方 tar 内 `model.int8.onnx` 为 133B Git-LFS 指针文件（二进制未上传）；本地字节级复验 ParseFromString 失败＝与设备传输无关 |

### 選型结论（第一轮实测硬数据）

「音质升一量级」在 sherpa-onnx 1.13.8 + 骁龙835 物理界内：**无现成可晋升档**——
- 唯一实时族人（int8 族）现役已是其质上限（上游无 Kokoro fp16/无 Melo 二进制 int8）；
- 质上界档（fp32 族）全部破 F-09 条款三；
- 转换自产 fp16 被子图类型传播墙 + 无 fp16 SIMD 双杀。

**候选 C（登记待决）**：`int8 重标定`——ORT quantize_static + 自建校准集
（校准 tokens 经 espeak 文规化管产生）→ 重标定后回环 CER 对照 0.12 基线复测。
收益**不确定**（量化噪声或显著收敛）、工作量约 0.5 天、RTF 预期同 int8 级。
默认档在候选 C 实测回填前**继续不动**（F-09 条款四零豁免）。

### 播放链清洁性验（本轮回测附带产出）

生产非流式路径实测核验：Kokoro rawSr=24000 → `outSr` 判据保持 24000 原生直通
（16k 判据仅对 ≤16k 引擎触发）→ **全链无隐性降采样**——排除了「播放面偷质」的低垂修复点。

### 运行时复证（2026-10-26 设备 d5b395cf，一加5T / 835 / Android 10）

批量①销毁存活复证（kvprobe / ttsquality 双成员，BACK 销毁 mid-flight，全 buffer
JobCancellation=0）附带的两条**独立运行时佐证**——转换器证据链与真机运行时一致：

1. **fp16 封档 #5 运行时同面**：`OfflineTts_newFromFile` 对
   `kokoro-multi-lang-v1_1-fp16/model.onnx` 报 Type Error——
   `albert_layer_groups.0/albert_layers.0/attention/Cast` 输出 `tensor(float16)` vs
   期望 `tensor(float)`，与本 ADR §转换面证据链的 albert attention Cast 边界**完全同一位置**。
2. **Melo int8 出局复证**：`vits-melo-tts-zh_en/model.int8.onnx` 运行时
   `Protobuf parsing failed`＝上游 LFS 133B 指针残缺的直接运行时表现（§各方转换为空互证）。
3. **int8 基线复测**：CER **0.13**（0.00/0.00/0.33/0.00/0.30，5 句空 0）∈ 在役基线
   0.12±0.01 ASR 回环噪声带；「可用」判据维持。
> 注：kvprobe（DEF-4 批量①成员）亦同时完成销毁存活复证（4 轮 prefill 全跑完，
> dumpsys 证实 BACK 后 Activity 已销毁而探针完整收束）——批量①真机闭环。

## 签署

- 起草：BUILD（用户直授，2026-10-23）。
- 本轮回测附带修复：DEF-4（DebugIntents ttsbench/ttsquality 探针 lifecycleScope 被
  「预载完成→服务接管」取消——同 2026-10-21 selftest 先例改进程级 scope；其余 24 处
  探针同族面登记待批量，不在本 ADR 混入）。
- 待办：候选 C（int8 重标定）经用户拍板后排产 → 实测回填 → ARCH/SEC/QA 复签 → 转 ACCEPTED。
