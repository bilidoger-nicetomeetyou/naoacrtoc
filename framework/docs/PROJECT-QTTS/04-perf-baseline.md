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
对照表第 2/3/4 节逐项值；偏差 >10% 需在卡里解释。
