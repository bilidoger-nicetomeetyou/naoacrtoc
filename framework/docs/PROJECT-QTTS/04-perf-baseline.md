# 性能基线（阶段 0 / 2026-10-21 · 未改生产代码前的测量）

> 用途：D-QTTS-r1~r4 各卡的「修改前」参考线。**不是**性能优化卡的立项依据——
> 若后续开 D-PERF 卡，需另行设计实验（本基线只做归因初判）。
> 原始证据：`/tmp/opencode/baseline/{cold1,cold2,z1,z2,z3,e1,e2,e3}.log`、
> `meminfo.txt` / `status.txt` / `cpu.txt` / `gfx.txt` / `audio_alerts.txt`。

## 1. 口径与条件

| 项 | 值 |
|---|---|
| 设备 | OnePlus 5T（`d5b395cf`），Android 29 / 8GB |
| 构建 | debug 包（会话 P 双语链 `add2a8a` 之后的同一源码树），**未改生产代码** |
| 现役引擎 | ASR = zipformer zh-en multi 默认档；TTS = **Kokoro int8**（择档主档）；LLM = Qwen3-0.6B-Q4_K_M，prefs threads=8 |
| 方法 | 每项 `force-stop` → `logcat -c` → `am start` → 以 logcat 时间戳对锚点求差 |
| 轮次注入 | `--es petsay`（只在 onCreate 生效——每轮冷启注回，见 §5 旁路） |
| 采样量 | 冷启动 ×7（cold1/cold2 + 5 个 petsay 轮都带完整冷启链）；对话轮 zh×3 + en×3 |

## 2. 冷启动（引擎加载链）

| 样本 | 安装校验→ASR 就绪 | →Kokoro 就绪 | →LLM 加载 | 合计→就绪 | 备注 |
|---|---|---|---|---|---|
| cold1 | 4.07s | 3.69s | 0.73s | **8.49s** | 模型已安装（新增 0/跳过 23） |
| cold2 | 4.07s | 3.71s | 0.72s | **8.51s** | 同上 |
| e1/e2/e3/z2/z3（5 轮） | ≈4.1s | ≈3.7s | ≈0.7s | 8.50-8.53s | 全部一致，离散度极小 |

- 就绪之后另有 **LLM 预热 prefill 1464-1496ms**（AppEngines warmUp，属于就绪后第一次可听前的固定开销）
  → 「冷启动到可对话（warm 完成）」≈ **10.0s**。
- 归因：**三引擎串行加载**是冷启主项（ASR 4.1s + Kokoro 3.7s + LLM 0.7s）。
  若要优化（如并行初始化/懒 TTS）属 D-PERF 范畴，r1-r4 不含此类改动。

## 3. 对话轮分段（注入路径，注入文本秒级回填）

| 轮 | 问题 | LLM（prefill+gen，tok） | 句数 | 音频时长 | TTS 合成墙钟 | **RTF（近似）** | 全轮墙钟 |
|---|---|---|---|---|---|---|---|
| z1 | 你好，你是谁呀？ | 487+1724ms（12tok，≈7 tok/s） | 1 | 2.14s | 10.68s | **4.99** | 12.9s |
| z2 | 今天天气怎么样？ | 278+651ms（12tok，≈18 tok/s） | 1 | 2.89s | 16.01s | **5.55** | 17.0s |
| z3 | 一加一等于几？ | 287+677ms（9tok，≈13 tok/s） | 1 | 1.72s | 9.10s | **5.30** | 10.1s |
| e1 | Hello, who are you? | 283+979ms（35tok，≈36 tok/s） | 2 | 1.89s | 11.69s | **6.17** | 13.0s |
| e2 | What is one plus one? | 406+713ms（22tok，≈31 tok/s） | 1 | 1.31s | 6.43s | **4.92** | 7.6s |
| e3 | How are you today? | 283+1019ms（32tok，≈31 tok/s） | 1 | 1.58s | 7.96s | **5.03** | 9.3s |

RTF 说明：`RTF = (最后一句合成完成 − LLM 完成) / 音频秒数`；logcat 毫秒粒度下为**近似值**，
且每个新进程的首个 zh 句含 jieba/espeak 懒初始化（此前已有 ≈7.5-12 的高值记录；
本轮 zh RTF 5.0-5.6 一致性更好，系 short-answer 形态 + int8 现役）。多句回答（e1 两句）
的累计 RTF 因句间播放衔接而偏高（6.17）。

### 分段初判（不先入为主归因冗余）
- **主导项 = TTS 合成（Kokoro int8，RTF ≈5）**：每费 1s 音频花 ≈5s 墙钟。
  整轮 7.6-17.0s 里 TTS 占 6.4-16.0s（≥85%）。
- 次项 = LLM 生成（zh 回答慢 7-18 tok/s、英文快 31-36 tok/s；
  prefill 278-487ms + 首轮 warmup prefill ~1.5s 固定开销）。
- ASR 段在注入路径被跳过（实时性≈亚秒级，此前自探测数据支撑；真实麦克风触发路径待真人走查）。
- **冗余清理（r1 死代码/R8 已剥离探针）与本瓶颈零关联**——r1-r4 卡不做性能承诺。

## 4. 资源快照（轮次全部结束后，同进程）

| 项 | 值 | 备注 |
|---|---|---|
| VmRSS | 1,045,824 kB（≈1.02GB） | 引擎常驻为主 |
| VmHWM | 1,055,080 kB | 峰值（含冷启解压/预热） |
| Native PSS | 546,224 kB | ONNX + llama 推理缓存 |
| Dalvik/Java heap | ~8.6MB（Dalvik PSS 8608kB） | 轻 |
| TOTAL PSS | 399,004 kB | 与 RSS 差为 mmap/共享页，口径并存记录 |
| Threads | 27（就绪态）→ **39（轮次后）** | 引擎内部线程池 + 会话播放栈 |
| CPU 稳态 | **1.3%**（1% user + 0.2% kernel） | 熄屏/浮层态，展示态会更高 |
| GC | 终窗 concurrent copying = 0；历史窗口偶见 1 次 | 无 GC 压力征兆 |
| AudioFlinger underrun | **0** | STATIC 播放路径稳 |
| gfx Janky | 77.78%（样本 18 帧，`50th=300ms`） | **采样偏置**：UI 熄屏/浮层态仅偶尔渲染，帧数太少不作论据（报告 N-3） |

## 5. 旁路与已知限差

1. **petsay 只要冷启动**：运行态重发 `am start --es petsay` 返回
   `delivered to top-most instance` 且零响应（onCreate-only 解析）→ 本基线轮次全部
   「force-stop + 冷启注回」。该缺陷归 D-QTTS-r4（生命周期语义）。
2. **真实麦克风触发没有时序样本**（摇头/真人说话链路未测，只注回验证编码/择档）。
3. gfx 数据只定性。underrun=0 与 GC 平稳可作播放/GC 健康结论。
4. **勿用本基线宣称 r1-r4 的性能收益**：卡内验收只要求「不退化」对照本基线。

## 6. 复测指引（每卡修改后）

```bash
# 冷启动：force-stop → logcat -c → am start --ez pet_autostart → 等「全部引擎就绪」
# 轮次：冷启 + --es petsay '<题>' → 抓 [ConvEngine] 识别 / [LlamaPort] prefill / [SherpaTts] 合成
# 资源：dumpsys meminfo com.naoacrtoc.app；run-as cat /proc/$(pidof ...)/status | grep -E 'Threads|VmRSS'
```
对照表第 2/3/4 节逐项值；偏差 >10% 需在卡里解释。**现役 Qwen3 定装起，回归对照表 =
§7**（r1-r4 名义基线转历史对照，见 §7.6）。

## 7. 现役基线（Qwen3-0.6B-Q4_K_M，D-QTTS-r5-d 定装 2026-10-22）

> 口径：**单实例生产链**（petsay/petloop 直注与端到端门禁路径）。r5-c convinject 双实例窗口
> （PSS 1,970,033KB / Threads 47）**不纳入本基线**，仅作 D-QTTS-r2 双实例内存隐患实证（ARCH 裁定）。
> 数据源：r5-c 首轮（2026-10-21 夜；原始 logcat 因会话盘重启丢失，数值入卡）+ 复证轮
> （2026-10-22，logcat 重采留档 /tmp/opencode/r5c/）；两轮一致项取区间。

### 7.1 装配与冷启

| 项 | 值 | 备注 |
|---|---|---|
| 内置体 | Qwen3-0.6B-Q4_K_M 396,705,472 B；sha256 `ac2d9771…d524a` | archive=assets/install=files 三体一致（r5-b 实证） |
| 首装复制（ADR-013 自解压） | ≈1.5-1.8s（396MB） | r5-b 实测；「新增 1 / 跳过 22 / 缺失 0」 |
| 冷启直注全链 | 冷启 + `--es petsay` 注回 ≤14s 窗闭环（预热→prefill→生成→TTS 首音频） | 复证轮实测 |
| G-10 端到端门禁 | **6/6 PASS 两轮**；生成 828/592ms、首音频 1447ms、全链 3157ms | ASR 372-389ms →「桃你叫什么名字」 |

### 7.2 LLM 分段（生产链）

| 项 | r5-c 两轮实测 | 对照（r4-b LFM 系名义值） |
|---|---|---|
| 预热 prefill | 1456-2275ms ok=true（复证 1457-1483ms） | 1464-1741ms 同量级 |
| 真实 prefill | 221-479ms（**复用前缀 65-66 tok 生效**） | 284-592ms |
| 生成 | zh 8-13 字 592-773ms；en 11-36 字 0.6-1.6s（tok≈字符 1:1） | 592-705ms / 9-10 字 |
| perfprobe threads 扫描 | threads=4 最优 prefill 711/732ms | 同形态 |

### 7.3 冒烟（各 ≥5 条固定样例，两口径）

- **生产链直注（petsay）**：zh×5 / en×5 全过、失败=0（答案正文不落生产日志 = 卫生设计，
  ARCH 裁定 EN 以此五条为准确率口径）；复证抽样 zh1/en3 与首轮逐位同形。
- **正文通道（convinject = InjectedConversation，生产同源代码路径）**：zh×5 答案录得
  （小猫 / 挠痒痒 / 今天天气不错 / 讲个! / 我有点啦～）；复证 zh3 答案同文。
  EN convinject → VTS-zh 合成 0.13s 短音 + zh-CTC ASR 空听 ERROR = **EN 正文通道缺口
  登记**（非 qwen3 回归；ARCH 裁定不修，双口径写法生效）。

### 7.4 selftest 分布

三轮 5 段：**PASS → ROUNDTRIP FAIL（短语2 CER 0.50「等于→的一」）→ PASS**＝同音字家族 +
VTS 合成抖动的**非确定 flake（2/3 PASS）**；ARCH 裁定不调阈值/不换短语/不改码，验收口径 =
「LLM 段 PASS + 无新增确定性 FAIL」。LLM 段锚点：prefill 26 tok / gen 116 tok / 9956ms /
reload OK / nCtx 2048（内置常量体，与生产 SAF 同 sha）。

### 7.5 资源（单实例窗）

| 项 | 值 |
|---|---|
| PSS TOTAL | 936,684KB（Native Heap dirty 481,456KB；与 §4「基线 RSS≈1GB」口径接续） |
| Threads | 37（纯生产链实例；r4 基线 27） |
| AudioFlinger underrun | 0（两轮全窗口） |
| 本进程 GC-freed 行 | 0（命中行属同日志他进程） |
| Choreographer Skipped | 每冷启实例 1-2 行（窗口创建期，无运行期重复） |

### 7.6 与 r1-r4 名义基线的关系

r1-r4 记录为 LFM2.5/Qwen2.5 时代名义基线；**自 r5-d 起本 §7 成为「不退化」对照的现役名义
基线**（Qwen3 定装），r1-r4 数值保留为历史对照不作回归门槛。探针签名判定随资产定装更新：
r4「第 2 轮起 ok=false」在 Qwen3 资产上消除终证（03 卡 r5-c §2）；新发现 A（prefillprobe
放大段 SIGABRT，探针脏 KV 结构性）persists 登记待 r2/r6 另裁；perfprobe KOKORO 段 v1_0
常量脱节照录（r4 已登记，不修）。

### 7.5 G-10-006 三重定义口径（r2 步 2 amend · 裁决 2026-10-22 二/三）

- **006a（主判据）**：首句合成效率 `RTF = synthMs / audioSec ≤ 6.0`，fresh/warm **同线**。
  测量窗 = 探针 sink 首句 `onSentence`（合成开始）→ 首块 `onTtsChunk`（Kokoro STATIC 全句
  合成完成）——**不含 prefill/生成/ASR**，与回答长度解耦；回归表现为 RTF 显著上跳。
- **006b（熔断）**：`firstAudio` wall-clock 上限，**fresh ≤ 25s / warm ≤ 22s**
  （fresh=本进程首次探针 tap 之前快照；warm=同进程第二轮起）。
  **wall-clock 与回答长度耦合**（Kokoro STATIC 单句 ≈ RTF5.3×audioSec）：
  6 字回答 fresh 12.1–12.6s / warm 9.8–9.9s；12 字正常回答 fresh ≈17–20s、
  warm ≈18–19s 仍在带内——**熔断只防卡死/异常长音频，不作性能主判据**；
  紧线（如 ≤13s）会把 12 字正常回答误杀，已裁决拒绝。
- **006c（记录）**：`fresh asrMs answerLen firstSentLen audioSec synthMs RTF firstAudio
  bytes sentences heard` 全部入探针 `PETLOOP 006c:` 结构化行（不断言）；
  prefill/genMs 由 `[ConvEngine]`/`[LlamaPort]` 产线行承载（r2 步1 已批同型偏差）。
- **fresh/warm 判定条件**：PetLoop object 级合成观测位——本进程任意探针 tap 之前
  `fresh=true`（runSession 前快照，防 self-tap 误判）；同进程二轮起 `fresh=false`；
  探针独占下 fresh 恒真；运行态重发（r4 语义 B）二轮起走 warm 线。
- **与 RTF≈5 测度带关系**：§7.2 RTF≈5 注记（kokoro int8 CPU 常态）；r2 步2 实测
  fresh RTF 5.34–5.36、warm 5.32–5.37 全带内，线 6.0 余量 ~10%——**006a 上跳即真实回归**。
- **断言结构**：G-10 门禁族 6 条核心不变（001–005+006 族），006 内拆
  006a/006b（断言）+006c（记录）→ 探针实际断言计数 7 项（A1 计数相应上调）。

- **短音频域裁定（O1，裁决 2026-10-22 四一）**：`audioSec<1.0` 时 RTF 宏观值被合成
  固定开销 α（实测反推 ≈0.4–0.6s）主导而自然膨胀（en#3 短句 12 字→audioSec 0.725→
  RTF 6.70；同轮 en#1/#2 audioSec 1.21/1.31 → RTF 5.05/4.86），**非回归**——
  该域 RTF 宏观定义语义失效。处置：`audioSec≥1.0` 才断言 `≤6.0`；`<1.0` 时
  006a=N/A 记录不断言（不计 FAIL/不进 DONE 计数），006c 照常记录 audioSec/RTF，
  避免误杀正常短句。批量终值表述：9 轮有效 = 8 轮 7/7 + 1 轮 6 断言 PASS + 006a N/A
  （等价口径：006b 及其余断言 100% PASS；006a 在 audioSec≥1.0 域 100% PASS）。

- **长音频域语义修正（006b 归一化，裁决 2026-10-22 十-2）**：`audioSec` 远超签线基线
  （≈1.6s）时 firstAudio 固定秒数被正常长回答击穿——r7 marker 实测案例：同激励回答
  6→15 字，audioSec 3.87、synthMs 21.3s、RTF 5.49–5.52 **仍在 006a 带内**（合成未慢，
  worktree A/B 钉因果：pre-r7 同激励 6 字/audioSec 1.642/RTF 5.40/firstAudio 12414），
  firstAudio 25.2–25.6s 越固定 25s 线——**006a PASS 而 006b 误杀**，为 O1 的镜像问题
  （宏观指标随音频长度非线性）。修正公式（两线同构、不同基线）：

  ```
  cap = BASE + max(0, audioSec − 1.6) × RTF_LIMIT × 1000
  BASE: fresh=25000 / warm=22000（固定秒数不动，短音频域线值不弱化）
  ```

  - **006a 是主判据、006b 是熔断**：合成效率回归由 006a（RTF≤6.0）把关；
    006b 只防「墙钟卡死/无输出假死」与远超 RTF 带的极端合成（增量项按 RTF_LIMIT
    折算而**非 synthMs 实测值**——合成实跑 3× 慢时，006a 判 FAIL 且 006b cap 不随
    实测 synthMs 自我豁免，超出部分仍熔断）；
  - 短音频域（audioSec≤1.6s）cap=BASE 恰等基线——线值不弱化；R2 罗盘轮
    （audioSec 1.642）cap=25252，firstAudio 12414 照常 PASS；
  - 裁决验证轮：r7 长答轮（audioSec 3.87）cap=38614、firstAudio 25592 → PASS；
    合成卡死轮（RTF 3×≈16）firstAudio≈68s → FAIL；
  - 断言证据：006c 行追加 `firstAudioCap=` 列（不断言，仅对照）；
  - 原固定线注记保留为历史口径（本 bullet 取代其断言语义，勘误口径 2026-10-22）。
