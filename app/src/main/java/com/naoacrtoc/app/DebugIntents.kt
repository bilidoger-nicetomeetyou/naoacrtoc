package com.naoacrtoc.app

import android.content.Intent
import androidx.lifecycle.lifecycleScope
import com.naoacrtoc.core.util.AppLog
import com.naoacrtoc.core.util.LogPrivacy
import com.naoacrtoc.app.pet.PetService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Debug 探针/注入意图**统一映射入口**（D-QTTS-r4c）。
 *
 * 收敛前：MainActivity.onCreate 里 26 个独立 `if (BuildConfig.DEBUG && extra)` 分支；
 * 收敛后：onCreate 与 onNewIntent 都走 [dispatch] 查同一张表。
 *
 * N-1 修复（04-perf-baseline §5）：原实现运行态重发 intent 只触发 onNewIntent，
 * onCreate 不再执行 → 26 个调试意图全部空转。本表按条目区分两类语义：
 *  - **探针类**（selftest/perf/vad系列、mic/src/各 bench/convtest/…）：运行态可重触发（修复面）
 *  - **coldOnly 类**（petsay/pet_autostart）：语义 B——生产幂等、仅冷启动生效；
 *    运行态重发给出**显式跳过日志**（不再静默空转）
 *
 * Debug-only 边界不变：release 下 [BuildConfig.DEBUG] 恒 false → dispatch 直接返回，
 * MainActivity 的调用点与全表被 R8 死分支剥离，release 不暴露任何探针。
 *
 * scope 照先例逐批迁移至进程级（DEF-4 缺陷族——activity 销毁取消诊断件）：
 *  - selftest（2026-10-21 一加5T 实测先例）、ttsbench/ttsquality（DEF-4 2026-10-23 实测）、
 *    Context-only 探针 9 处 + convtest/convinject（DEF-4 批量① 2026-10-26）→ probeScope；
 *  - **批次②（待单开卡）**：Activity 签名探针 9 处（VadTiming/VadCal/VadProbe/MicRecord/
 *    AcousticLoopback/SrcTest/MicProbe/PetLoop/petstress）仍 lifecycleScope——进程化前
 *    须先做签名重构（Activity→Context），否则失去取消保护而体用 activity；
 *  - petstorm 是非协程直调（PetStormProbe 自管）。
 *
 * 探针独占（probeExclusive，petloop/llmbench/vadab/pipelineprobe/convtest/convinject 影响
 * 预载与服务豁免，ADR-014 附）仍留在 MainActivity.onCreate，语义最近，不进本表。
 */
object DebugIntents {

    private const val TAG = "DebugIntents"

    private data class Entry(
        val key: String,
        val coldOnly: Boolean = false,
        val present: (Intent) -> Boolean = { it.getBooleanExtra(key, false) },
        val start: (MainActivity, Intent) -> Unit,
    )

    /**
     * 探针统一进程级 scope（DEF-4 批量①——同 selftest 2026-10-21 实测先例：
     * activity 随桌宠启动销毁时 lifecycleScope 会把诊断件中途取消）。
     * 批次②：Activity 签名探针改动见类头注（仍 lifecycleScope）。
     */
    private val probeScope = CoroutineScope(Dispatchers.Default)

    private val ENTRIES = listOf(
        // 仅 Debug 构建：门禁 G-02 的机器可测入口
        // adb shell am start -n com.naoacrtoc.app/.MainActivity --ez pet_autostart true
        // Debug 注入文本驱动的生产会话：--es petsay "你好"（服务转发给 PetService）
        // 语义 B：以上两者都仅冷启动生效（运行态重发 → 跳过日志）
        Entry("petsay",
              coldOnly = true,
              present = { !it.getStringExtra("petsay").isNullOrEmpty() }) { a, i ->
            a.startService(
                Intent(a, PetService::class.java).putExtra("petsay", i.getStringExtra("petsay")),
            )
        },
        Entry("pet_autostart", coldOnly = true) { a, _ ->
            a.startService(Intent(a, PetService::class.java))
        },

        // 仅 Debug 构建：语音引擎自检（G-03-001/002/003）
        // adb shell am start -n com.naoacrtoc.app/.MainActivity --ez selftest true
        // 实测（2026-10-21 一加5T）：activity 随桌宠启动销毁时 lifecycleScope 会把
        // 自检中途取消（ASR[zh]-LOAD FAIL JobCancellationException）。探针是诊断件，
        // 必须活过 activity 销毁 → 用进程级 scope，不用 lifecycleScope。
        Entry("selftest") { a, _ ->
            CoroutineScope(Dispatchers.Default).launch {
                com.naoacrtoc.app.speech.SpeechSelfTest.runAll(a.applicationContext)
            }
        },

        // 仅 Debug 构建：性能探针（真机）
        // adb shell am start -n com.naoacrtoc.app/.MainActivity --ez perf true
        Entry("perf") { a, _ ->
            probeScope.launch { com.naoacrtoc.app.speech.PerfProbe.run(a.applicationContext) }
        },

        // 仅 Debug 构建：TTS 引擎横向对比
        // adb shell am start -n com.naoacrtoc.app/.MainActivity --ez ttsbench true
        // DEF-4（2026-10-23 一加5T 实测）：预载完成→服务接管时 activity 销毁，
        // lifecycleScope 会在探针中途 cancel——ASCII 同 selftest 2026-10-21 先例，改进程级 scope。
        Entry("ttsbench") { a, _ ->
            CoroutineScope(Dispatchers.Default).launch {
                com.naoacrtoc.app.speech.TtsBench.run(a.applicationContext)
            }
        },

        // 仅 Debug 构建：TTS 质量（ASR 回环 CER）
        // adb shell am start -n com.naoacrtoc.app/.MainActivity --ez ttsquality true
        // DEF-4（同上——本轮实测：ASR 探针就绪后 1ms 被取消 Job was cancelled）
        Entry("ttsquality") { a, _ ->
            CoroutineScope(Dispatchers.Default).launch {
                com.naoacrtoc.app.speech.TtsQuality.run(a.applicationContext)
            }
        },

        // 仅 Debug 构建：ASR 档实测（DEF-20——延迟 RTF + auto/en 语种档对比）
        // adb shell am start -n com.naoacrtoc.app/.MainActivity --ez asrbench true
        Entry("asrbench") { a, _ ->
            CoroutineScope(Dispatchers.Default).launch {
                com.naoacrtoc.app.speech.AsrBench.run(a.applicationContext)
            }
        },

        // 仅 Debug 构建：流式 vs 阻塞 首字延迟对比
        // adb shell am start -n com.naoacrtoc.app/.MainActivity --ez streamprobe true
        Entry("streamprobe") { a, _ ->
            probeScope.launch { com.naoacrtoc.app.speech.StreamTtsProbe.run(a.applicationContext) }
        },

        // 仅 Debug 构建：句级流水线收益探针
        // adb shell am start -n com.naoacrtoc.app/.MainActivity --ez pipelineprobe true
        Entry("pipelineprobe") { a, _ ->
            probeScope.launch { com.naoacrtoc.app.speech.PipelineProbe.run(a.applicationContext) }
        },

        // 仅 Debug 构建：端到端实时对话（需要真实麦克风输入）
        // adb shell am start -n com.naoacrtoc.app/.MainActivity --ez convtest true
        // D-QTTS-r2 步1：改复用 AppEngines 单例（N-2 双实例消除），不再内联自建引擎。
        // 探针独占跳过了 MainActivity 侧预载，这里显式补齐（startPreload 幂等）；
        // 会话 ephemeral=true（勾选②）+ ConvTest sink：生产回调抑制，不污染落盘/桌宠状态。
        Entry("convtest") { a, _ ->
            probeScope.launch {
                val ctx = a.applicationContext
                com.naoacrtoc.app.engine.AppEngines.startPreload(ctx)
                // 就绪轮询（预载失败/超时快速丢弃，无静默回落）
                var waited = 0L
                while (com.naoacrtoc.app.engine.AppEngines.engine() == null && waited < 120_000L) {
                    if (!com.naoacrtoc.app.engine.AppEngines.preloadActive() &&
                        com.naoacrtoc.app.engine.AppEngines.pipeline.value !=
                        com.naoacrtoc.core.pipeline.PetState.LOADING
                    ) break
                    kotlinx.coroutines.delay(200)
                    waited += 200
                }
                val e = com.naoacrtoc.app.engine.AppEngines.engine()
                if (e != null) {
                    AppLog.i("ConvTest", "[N-2] 复用 AppEngines 单例（双实例消除，r2 步1）")
                    AppLog.i("ConvTest", "引擎就绪，8 秒后自动开始一轮对话")
                    kotlinx.coroutines.delay(8_000)
                    e.startListening(
                        ephemeral = true,
                        sink = object : com.naoacrtoc.app.conversation.SessionSink {
                            override fun onState(st: com.naoacrtoc.core.pipeline.PetState) {
                                AppLog.i("ConvTest", "状态 → $st")
                            }
                            override fun onHeard(text: String) {
                                AppLog.i("ConvTest", "听到: ${LogPrivacy.textMeta(text)}")
                            }
                            override fun onAnswer(text: String) {
                                AppLog.i("ConvTest", "回答: ${LogPrivacy.textMeta(text)}")
                            }
                        },
                    )
                } else {
                    AppLog.e("ConvTest", "AppEngines 引擎未就绪，丢弃本轮 convtest（原 init 失败同语义）")
                }
            }
        },

        // 仅 Debug 构建：控制面注入探针（D-ROUTE-03b——复现「点击浮窗」生产通路）
        // adb shell am start -n com.naoacrtoc.app/.MainActivity --ez pettap true
        // 经控制面 publish RequestSessionStart（与浮窗点击同链——录音→识别→回答→
        // 朗读；sink=null=生产回调面，ephemeral=false= chatLog/persist 真实落盘），
        // 不走探针直调——复现 D-ROUTE-03 生产唯一通道的金出处。
        Entry("pettap") { a, _ ->
            // r11 缺陷（已修）：本条原挂 activity 的 lifecycleScope——pettap 非
            // 探针独占（ADR-014 对照：convtest/petloop 等），MainActivity 会
            // autoStartPet → finish()（桌宠独立存活），activity 随之销毁 →
            // lifecycleScope 取消 → 引擎等待循环静默死亡，「命中 pettap」之后再无
            // 任何日志（2026-10-23 一加5T 两次复现，18:00:45 / 18:02:59）。
            // 与 selftest 同一缺陷族（见上方 selftest 注释）→ 修法同款：进程级 scope
            // 活过 activity 销毁。publish 无需 activity 实例，进程在即可达。
            CoroutineScope(Dispatchers.Default).launch {
                try {
                    val ctx = a.applicationContext
                    com.naoacrtoc.app.engine.AppEngines.startPreload(ctx)
                    var waited = 0L
                    while (com.naoacrtoc.app.engine.AppEngines.engine() == null &&
                        waited < 120_000L
                    ) {
                        if (!com.naoacrtoc.app.engine.AppEngines.preloadActive() &&
                            com.naoacrtoc.app.engine.AppEngines.pipeline.value !=
                            com.naoacrtoc.core.pipeline.PetState.LOADING
                        ) break
                        kotlinx.coroutines.delay(200)
                        waited += 200
                        // 进度印章：等待期不再「黑箱静默」，8 条以内封顶（120s/15s）
                        if (waited % 15_000L == 0L) {
                            AppLog.i("Probe", "pettap 等待引擎 ${waited / 1000}s（预载中）")
                        }
                    }
                    if (com.naoacrtoc.app.engine.AppEngines.engine() == null) {
                        AppLog.e(
                            "Probe",
                            "pettap：引擎未就绪（waited=${waited / 1000}s），丢弃本轮（无静默回落）",
                        )
                        return@launch
                    }
                    AppLog.i("Probe", "pettap → 控制面 RequestSessionStart（浮窗点击复现）")
                    // 收讫判据看 ConvEngine 的 handleRouterEvent 印章（SharedFlow
                    // 无 replay——publish 返回 true 不等于有人收到，双印才闭环）。
                    com.naoacrtoc.core.router.AppRouter.publish(
                        com.naoacrtoc.core.router.RouterEvent.RequestSessionStart,
                    )
                } finally {
                    AppLog.i("Probe", "pettap 探针协程终态（engineReady=${com.naoacrtoc.app.engine.AppEngines.engine() != null}）")
                }
            }
        },

        // 仅 Debug 构建：Silero VAD 增益扫描（DEF-13c 一次件，真人 WAV × 增益档曲线）
        // adb shell am start -n com.naoacrtoc.app/.MainActivity --ez vadgainprobe true
        Entry("vadgainprobe") { a, _ ->
            probeScope.launch { com.naoacrtoc.app.speech.VadGainProbe.run(a.applicationContext) }
        },

        // 仅 Debug 构建：端到端链路（注入音频自举，无需真人说话）
        // adb shell am start -n com.naoacrtoc.app/.MainActivity --ez convinject true --es q
        Entry("convinject") { a, i ->
            val q = i.getStringExtra("q") ?: "你好，你叫什么名字"
            probeScope.launch {
                com.naoacrtoc.app.conversation.InjectedConversation(a.applicationContext).run(q)
            }
        },

        // 仅 Debug 构建：prefill 性能探针（分辨冷启动 vs 批处理失效）
        // adb shell am start -n com.naoacrtoc.app/.MainActivity --ez prefillprobe true
        Entry("prefillprobe") { a, _ ->
            probeScope.launch { com.naoacrtoc.app.speech.PrefillProbe.run(a.applicationContext) }
        },

        // 仅 Debug 构建：prefill 线程扩展性扫描
        // adb shell am start -n com.naoacrtoc.app/.MainActivity --ez prefillthreads true
        Entry("prefillthreads") { a, _ ->
            probeScope.launch { com.naoacrtoc.app.speech.PrefillThreads.run(a.applicationContext) }
        },

        // 仅 Debug 构建：多轮对话 KV 前缀缓存验证
        // adb shell am start -n com.naoacrtoc.app/.MainActivity --ez kvprobe true
        Entry("kvprobe") { a, _ ->
            probeScope.launch { com.naoacrtoc.app.speech.KvProbe.run(a.applicationContext) }
        },

        // 仅 Debug 构建：r7 控制点实测（方案 b system 尾部语言约束的 prefill 与复用代价）
        // adb shell am start -n com.naoacrtoc.app/.MainActivity --ez langprobe true
        Entry("langprobe") { a, _ ->
            probeScope.launch { com.naoacrtoc.app.speech.LangProbe.run(a.applicationContext) }
        },

        // 仅 Debug 构建：LLM 候选基准（候选 GGUF 先 adb push 到 files/llmbench/）
        // adb shell am start -n com.naoacrtoc.app/.MainActivity --ez llmbench true
        Entry("llmbench") { a, _ ->
            probeScope.launch { com.naoacrtoc.app.llm.LlmBench.run(a.applicationContext) }
        },

        // 仅 Debug 构建：悬浮窗生命周期压力测试（复现「点几下 → 黑屏」）
        // 仅 Debug 构建：VAD 时序诊断（验证录音能否正确切分）
        // adb shell am start -n com.naoacrtoc.app/.MainActivity --ez vadtiming true
        Entry("vadtiming") { a, _ ->
            a.lifecycleScope.launch { com.naoacrtoc.app.speech.VadTiming.run(a) }
        },

        // 仅 Debug 构建：小模型退化测试（首个 token 即 EOS → 空回答）
        // adb shell am start -n com.naoacrtoc.app/.MainActivity --ez degenerate true
        Entry("degenerate") { a, _ ->
            probeScope.launch { com.naoacrtoc.app.speech.DegenerateProbe.run(a.applicationContext) }
        },

        // 仅 Debug 构建：声学回环测试（手机自播自录，判定 ASR 对真实录音是否可用）
        // adb shell am start -n com.naoacrtoc.app/.MainActivity --ez loopback true
        Entry("loopback") { a, i ->
            val say = i.getStringExtra("say") ?: "你好你叫什么名字"
            a.lifecycleScope.launch { com.naoacrtoc.app.speech.AcousticLoopback.run(a, say) }
        },

        // 仅 Debug 构建：VAD 阈值实测校准（不再猜阈值）
        // adb shell am start -n com.naoacrtoc.app/.MainActivity --ez vadcal true
        Entry("vadcal") { a, _ ->
            a.lifecycleScope.launch { com.naoacrtoc.app.speech.VadCal.run(a) }
        },

        // 仅 Debug 构建：VAD A/B（Silero vs EnergyVad，R-16 取证）
        // adb shell am start -n com.naoacrtoc.app/.MainActivity --ez vadab true
        Entry("vadab") { a, i ->
            val say = i.getStringExtra("say") ?: "你好你叫什么名字"
            a.lifecycleScope.launch { com.naoacrtoc.app.speech.VadProbe.run(a, say) }
        },

        // 仅 Debug 构建：真实麦克风录音（两步闭环验证第一步）
        // adb shell am start -n com.naoacrtoc.app/.MainActivity --ez micrecord true --ei sec
        Entry("micrecord") { a, i ->
            val sec = i.getIntExtra("sec", 10)
            val nm = i.getStringExtra("name") ?: "mic"
            a.lifecycleScope.launch { com.naoacrtoc.app.speech.MicRecord.run(a, sec, nm) }
        },

        // 仅 Debug 构建：麦克风 AudioSource 选型（VOICE_RECOGNITION 可能过度预处理）
        // adb shell am start -n com.naoacrtoc.app/.MainActivity --ez srctest true
        Entry("srctest") { a, _ ->
            a.lifecycleScope.launch { com.naoacrtoc.app.speech.SrcTest.run(a) }
        },

        // 仅 Debug 构建：麦克风信号实测（区分「没声音」与「阈值太高」）
        // adb shell am start -n com.naoacrtoc.app/.MainActivity --ez micprobe true
        Entry("micprobe") { a, _ ->
            a.lifecycleScope.launch { com.naoacrtoc.app.speech.MicProbe.run(a) }
        },

        // 仅 Debug 构建：完整闭环门禁（注入音频，无需真人说话）
        // adb shell am start -n com.naoacrtoc.app/.MainActivity --ez petloop true
        Entry("petloop") { a, i ->
            val wavN = i.getStringExtra("wav")
            val forcedQ = i.getStringExtra("q")
            val fe = i.getBooleanExtra("forceempty", false)
            a.lifecycleScope.launch { com.naoacrtoc.app.pet.PetLoop.run(a, wavN, forcedQ, fe) }
        },

        // 前台路径重启风暴回归
        // adb shell am start -n com.naoacrtoc.app/.MainActivity --ez petstorm true --ei n 8
        Entry("petstorm") { a, i ->
            val n = i.getIntExtra("n", 8)
            com.naoacrtoc.app.pet.PetStormProbe(a).run(n)
        },
        // 仅 Debug 构建：旧版 startService 压测（保留对比用）
        // adb shell am start -n com.naoacrtoc.app/.MainActivity --ez petstress true --ei n 5
        Entry("petstress") { a, i ->
            val n = i.getIntExtra("n", 8)
            a.lifecycleScope.launch {
                delay(1500)
                com.naoacrtoc.app.pet.PetStress.run(a, n)
            }
        },
    )

    /**
     * 统一入口。coldStart=false 时 coldOnly 条目（petsay/pet_autostart）写跳过日志，
     * 其余条目照常重触发（N-1 修复面）。
     */
    fun dispatch(activity: MainActivity, intent: Intent?, coldStart: Boolean) {
        if (!com.naoacrtoc.app.BuildConfig.DEBUG) return
        val it = intent ?: return
        for (e in ENTRIES) {
            if (!e.present(it)) continue
            if (e.coldOnly && !coldStart) {
                AppLog.i(TAG, "忽略 ${e.key}（语义 B：仅冷启动生效，运行态不重触发）")
                continue
            }
            AppLog.i(TAG, "命中 ${e.key}（coldStart=$coldStart）")
            e.start(activity, it)
        }
    }
}
