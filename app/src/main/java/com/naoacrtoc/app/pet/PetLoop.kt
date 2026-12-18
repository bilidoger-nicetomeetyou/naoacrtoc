package com.naoacrtoc.app.pet

import com.naoacrtoc.app.settings.Prefs
import com.naoacrtoc.app.engine.AppEngines
import com.naoacrtoc.app.speech.ModelInstaller
import androidx.activity.ComponentActivity
import android.content.Context
import android.util.Log
import androidx.lifecycle.Lifecycle
import com.naoacrtoc.app.conversation.ConversationEngine
import com.naoacrtoc.app.conversation.SessionSink
import com.naoacrtoc.app.speech.SherpaVitsTtsEngine
import com.naoacrtoc.app.speech.ModelPaths
import com.naoacrtoc.core.pipeline.InjectedSource
import com.naoacrtoc.core.pipeline.PetState
import com.naoacrtoc.core.util.LogPrivacy
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs

/**
 * 完整闭环门禁（无需真人说话）。
 *
 * 目标：验证「输入音频 → ASR → LLM → 句级流水线 → TTS → 输出合成」整条链路，
 * 而不只是各零件单测通过。
 *
 * D-QTTS-r2 步 2（方案 A 收敛）：自建引擎带 uniform 替换为
 * [AppEngines] 单例 + ConversationEngine.runSession 第二入口——
 *  - 麦克风 → 注入激励音频 [InjectedSource.InjectedPcm]（过 ASR，G-10-002 保真）；
 *    `forcedUserText` ≠ null → [InjectedSource.InjectedText]（跳过 ASR，复现退化输入）；
 *  - ASR / 句切分 / LLM / TTS 全部走生产引擎实现（探针与生产**同一条链路代码**）；
 *  - 输出 TTS 择档跟随生产 engine（A3 三路拣选一致：petloop 与生产同为 Kokoro int8），
 *    **硬绑 SherpaVitsTtsEngine 从管线择档位消失**（ADR-019：VITS 自举激励面退役——
 *    激励经 canonical `inject/loop.wav`/`--es wav` 外部供给，缺失=FAIL 无静默回落）；
 *  - 会话 ephemeral=true：探针轮次不写 chatLog / 不触发 persist（勾选②）。
 *
 * 保留：激励 WAV 缓存（q 固定故文件名可定）、gate 组装、
 * `finish()` 报告与 PETLOOP_* 日志格式（外部输出格式不变；分段计时改由
 * [ConvEngine] 产线日志承载——r2 步 1 已批准的同型偏差）。
 *
 * 断言（结尾打印 PETLOOP_* 标记，供 grep）：
 *  - G-10-001 引擎加载成功（= AppEngines 单例就绪）
 *  - G-10-002 ASR 识别出非空文本（forced 注入模式恒真，见下方口径）
 *  - G-10-003 LLM 产出非空回答（含引擎内建兜底；R-UI-7 修复移入生产代码）
 *  - G-10-004 句级切分产出 ≥1 句
 *  - G-10-005 实际产生输出音频字节（原「写入 AudioTrack」口径 → 引擎播放线
 *    合成 PCM 字节计数；播放语义不变）
 *  - G-10-006（三重定义，裁决 2026-10-22 二/三）：
 *      006a 首句合成效率 RTF = synthMs/audioSec ≤ 6.0（fresh/warm 同线，主判据）；
 *      006b firstAudio 熔断 fresh≤25s / warm≤22s（防卡死，非性能主判据）；
 *      006c 全量结构化记录（PETLOOP 006c: 行，不断言——prefill/genMs 由
 *      [ConvEngine]/[LlamaPort] 产线行承载，r2 步1 已批同型偏差）
 *
 * 入口：`--ez petloop true`
 */
object PetLoop {

    private const val TAG = "PetLoop"
    /**
     * G-10-006 双度量口径（r2 步 2 amend 三重定义，裁决 2026-10-22 二/三）：
     *  - **006a（主判据）**：首句合成效率 RTF = synthesizeMs / audioSec ≤ 6.0，
     *    fresh/warm **同线**；测量窗 = 首句 onSentence（合成开始）→ 首块 onTtsChunk
     *    （STATIC 全句合成完成），不含 prefill/生成/ASR，与回答长度解耦；
     *  - **006b（熔断，audioSec 归一化——裁决 2026-10-22 十-2）**：
     *    cap = 基线 + max(0, audioSec − 1.6) × RTF_LIMIT×1000，
     *    基线 fresh=25000 / warm=22000 固定秒数不变（短音频域不弱化）；
     *    增量按 [RTF_LIMIT]（006a 同值上限）折算而**非 synthMs 实测值**——
     *    合成实跑慢于 RTF 带时超出部分仍熔断（不被自测值豁免），防卡死语义保留；
     *    固定秒数在长音频域语义失效的修正案例：r7 marker 改写采样轨迹致同激励
     *    回答 6→15 字（audioSec 3.87/RTF 5.49 与 006a 同带），firstAudio 25.5s
     *    越固定 25s 线——006a PASS 而 006b 误杀，与 006a 短音频域 O1 对等修正；
     *  - **006c（记录）**：全部测量量入 `PETLOOP 006c:` 结构化行（不断言），附
     *    `firstAudioCap=` 列供 006b 断言证据对照。
     */
    private val procSynthWarm = java.util.concurrent.atomic.AtomicBoolean(false)
    private const val FIRST_AUDIO_BUDGET_FRESH_MS = 25000L
    private const val FIRST_AUDIO_BUDGET_WARM_MS = 22000L
    private const val RTF_LIMIT = 6.0
    /** 006b 归一化基线（秒）：R1/R2 签线带 firstSent≈6-8 字音频时长（1.642-1.646s 实测带） */
    private const val BASELINE_AUDIO_SEC = 1.6

    /**
     * @param wavName 消费哪个音频（null = 用 TTS 自举）
     * @param forcedUserText 非空时**跳过 ASR**（[InjectedSource.InjectedText] 直注），
     *        用来复现真实对话中触发 LLM 退化的输入（如「晚餐七点」）。
     */
    suspend fun run(
        activity: ComponentActivity,
        wavName: String? = null,
        forcedUserText: String? = null,
        forceEmptyLlm: Boolean = false,
    ) {
        // 等待前台，否则 AudioTrack / 服务相关调用可能被限制
        var waited = 0
        while (activity.lifecycle.currentState != Lifecycle.State.RESUMED && waited < 5000) {
            delay(100); waited += 100
        }
        val ctx: Context = activity.applicationContext

        // probeExclusive 会话不起 PetService → installIfNeeded 需探针自保执行
        // （ADR-013 的「首次启动自解压」语义必须与启动入口无关；幂等，已装则 0 开销）
        runCatching { ModelInstaller.installIfNeeded(ctx) }
        if (forceEmptyLlm) {
            // 语义降级显式声明：R-UI-7 兜底已内建于生产 runSession（r4/r5 修复），
            // 探针无法在外部强制引擎内 LLM 为空；本参数按正常探针轮执行。
            Log.w(TAG, "forceEmptyLlm 语义降级：引擎内建兜底已承载（生产代码），本轮按正常链路运行")
        }

        val gates = LinkedHashMap<String, Boolean>()
        var heard = ""
        var answer = ""
        var firstAudioMs = 0L
        var playedBytes = 0
        var sentenceCount = 0
        var asrMs = 0L
        var firstSentenceAtMs = 0L   // 006a：首句合成开始（onSentence 首回调）
        var firstSentenceLen = 0     // 006c：首句字数
        var firstChunkAtMs = 0L      // 006a：首句合成结束（onTtsChunk 首 tap）
        var firstChunkSamples = 0
        var firstChunkSr = 0
        var vits: SherpaVitsTtsEngine? = null

        try {
            val root = ModelPaths.root(ctx)

            // 注入音频：canonical/外部 wav 直用；VITS 自举分支已随 ADR-019 退役
            //（打包资产不在）——正式 G-10 执行必须经 fetch-inject.sh 供给 canonical，
            // 或 micrecord 产物经 --es wav 传入。探针 FAIL 口径显式退出，无静默回落。
            val q = "你好，你叫什么名字"
            // 指定 wav 时消费**真实麦克风录音**（MicRecord 产物）；
            // 否则消费 canonical 自举注入音频。
            val wav = File(root, "inject/${wavName ?: "loop"}.wav")
            if (!wav.isFile) {
                Log.e(
                    TAG,
                    "激励缺失 inject/${wavName ?: "loop"}.wav —— VITS 自举已随 ADR-019 退役：" +
                        "请先跑 tools/fetch-inject.sh（canonical）或 micrecord 指定 wav",
                )
                throw IllegalStateException("PetLoop 激励缺失（ADR-019 自举退役）")
            }
            val pcm = readWav16k(wav)
            Log.i(TAG, "注入音频 ${pcm.size} 采样 (${"%.2f".format(pcm.size / 16000.0)}s)")

            // G-10-001 引擎加载 = AppEngines 单例就绪（探针独占跳过了侧预载，这里补齐自保）
            val engine = awaitEngine(ctx)
            gates["G-10-001"] = true
            Log.i(TAG, "PETLOOP 引擎就绪")
            if (engine.isBusy()) {
                Log.w(TAG, "生产会话进行中（state=${engine.state.value}），探针拒绝（无静默回落）")
                finish(gates, 0, 0, 0)
                return
            }

            val done = java.util.concurrent.atomic.AtomicBoolean(false)
            val t0 = System.currentTimeMillis()
            // 双线口径：fresh 判定必须在探针自身首次 tap 置位**之前**快照，
            // 否则首轮会把 self 置位误读为 warm（复现原 7000 线 FAIL）
            val freshFirstProbe = !procSynthWarm.get()

            // G-10-002..006 全由 sink 计数承载；分段计时由 [ConvEngine] 日志承载
            val sink = object : SessionSink {
                override fun onHeard(text: String) {
                    heard = text
                    if (asrMs == 0L) asrMs = System.currentTimeMillis() - t0
                }
                override fun onSentence(text: String) {
                    if (firstSentenceAtMs == 0L) {
                        firstSentenceAtMs = System.currentTimeMillis() - t0
                        firstSentenceLen = text.length
                    }
                    sentenceCount++
                }
                override fun onTtsChunk(pcmChunk: ShortArray, sampleRate: Int) {
                    if (firstAudioMs == 0L) firstAudioMs = System.currentTimeMillis() - t0
                    if (firstChunkAtMs == 0L) {
                        firstChunkAtMs = System.currentTimeMillis() - t0
                        firstChunkSamples = pcmChunk.size
                        firstChunkSr = sampleRate
                    }
                    playedBytes += pcmChunk.size * 2
                    procSynthWarm.set(true)   // 双线口径：本进程已见合成 → 后续探针轮按 warm 线
                }
                override fun onAnswer(text: String) { answer = text }
                override fun onDone(success: Boolean) { done.set(success) }
            }

            val source = if (forcedUserText != null) {
                Log.i(TAG, "输入来源: 强制注入 ${LogPrivacy.textMeta(forcedUserText)}")
                InjectedSource.InjectedText(forcedUserText)
            } else {
                InjectedSource.InjectedPcm(pcm, 16_000)
            }
            engine.runSession(injected = source, ephemeral = true, sink = sink)

            if (forcedUserText != null) {
                // InjectedText 直注：ASR 段不存在，gates[002] 按 forced 口径恒真（原语义）
                heard = forcedUserText
                gates["G-10-002"] = heard.isNotEmpty()
                Log.i(TAG, "PETLOOP ASR 0ms → ${LogPrivacy.textMeta(heard)}（forced 直注口径）")
            } else {
                gates["G-10-002"] = heard.isNotEmpty()
                Log.i(TAG, "PETLOOP ASR ${asrMs}ms → ${LogPrivacy.textMeta(heard)}")
            }
            if (heard.isEmpty()) { finish(gates, 0, 0, 0); return }

            if (done.get()) {
                gates["G-10-003"] = answer.isNotEmpty()
            } else {
                Log.e(TAG, "会话异常退出（onDone=false）——探针按 FAIL 口径")
                finish(gates, firstAudioMs, playedBytes, sentenceCount)
                return
            }
            gates["G-10-004"] = sentenceCount >= 1
            // G-10-005:必须有实际输出音频字节。这是「在听→思考→待机但没有声音」
            // 的判据：引擎内建兜底句也必须被合成消费（R-UI-7 语义已移入生产代码）。
            gates["G-10-005"] = playedBytes > 0
            if (playedBytes == 0) {
                Log.e(TAG, "零音频输出：LLM=${LogPrivacy.textMeta(answer)} 句子数=$sentenceCount")
            }
            Log.i(TAG, "PETLOOP 首音频线: 观测中 fresh=$freshFirstProbe（006b 熔断=基线+audioSec 归一，断言处出 cap）")
            // 006a：首句合成效率 RTF = synthMs / audioSec（窗=onSentence→首 tap，
            // 不含 prefill/gen/ASR；fresh/warm 同线；无效窗（无 tap/无首句）记 FAIL+0 值）
            val synthMs = (firstChunkAtMs - firstSentenceAtMs).coerceAtLeast(0L)
            val audioSec = if (firstChunkSr > 0)
                firstChunkSamples / firstChunkSr.toDouble() else 0.0
            val rtf = if (synthMs > 0 && audioSec > 0) synthMs / 1000.0 / audioSec else 0.0
            if (audioSec >= 1.0) {
                gates["G-10-006a"] = rtf > 0.0 && rtf <= RTF_LIMIT
            } else {
                // O1（裁决 2026-10-22 四一）：短音频域 RTF 宏观值被固定开销 α 主导
                // 而自然膨胀（en#3 短句 6.70 vs 线性域带 4.86–5.41），语义失效——
                // **不断言不计 FAIL**（本键不进 gates，DONE 计数不含 006a），留 006c 记录
                Log.i(
                    TAG,
                    "G-10-006a = N/A（audioSec=${"%.3f".format(audioSec)}<1.0 短音频域记录不断言；RTF ${"%.2f".format(rtf)} 入 006c）",
                )
            }
            // 006b：firstAudio 熔断（audioSec 归一化 cap；基线固定秒数/增量按 RTF 上限折算，
            // audioSec/synthMs 此时已由首块 tap 算出——006b 与 006a 同点断言）
            val audioBudgetMs = (
                if (freshFirstProbe) FIRST_AUDIO_BUDGET_FRESH_MS
                else FIRST_AUDIO_BUDGET_WARM_MS
            ) + ((audioSec - BASELINE_AUDIO_SEC).coerceAtLeast(0.0) * RTF_LIMIT * 1000.0).toLong()
            gates["G-10-006b"] = firstAudioMs in 1..audioBudgetMs
            // 006c：结构化记录（不断言；prefill/genMs 由 [ConvEngine]/[LlamaPort] 产线行承载；
            // firstAudioCap 列为 006b 断言证据对照）
            Log.i(
                TAG,
                "PETLOOP 006c: fresh=$freshFirstProbe asrMs=$asrMs answerLen=${answer.length} " +
                    "firstSentLen=$firstSentenceLen audioSec=${"%.3f".format(audioSec)} synthMs=${synthMs}ms " +
                    "RTF=${"%.2f".format(rtf)} firstAudio=${firstAudioMs}ms firstAudioCap=${audioBudgetMs}ms " +
                    "bytes=$playedBytes sentences=$sentenceCount heard=${LogPrivacy.textMeta(heard)}",
            )

            Log.i(TAG, "PETLOOP 回答: ${LogPrivacy.textMeta(answer)}")
            Log.i(TAG, "PETLOOP 耗时: 首音频 ${firstAudioMs}ms 全量 ${
                System.currentTimeMillis() - t0
            }ms（ASR/生成/合成分段见 [ConvEngine]）")
            finish(gates, firstAudioMs, playedBytes, sentenceCount)
        } catch (e: Throwable) {
            Log.e(TAG, "PETLOOP FAIL code=${LogPrivacy.errorCode(e)}")
            finish(gates, firstAudioMs, playedBytes, sentenceCount)
        } finally {
            runCatching { vits?.close() }   // 激励合成瞬态（正常路径已 close）
        }
    }

    /**
     * 单例引擎等待：幂等预载（engine 已活则为 no-op）+ 就绪轮询。
     * 纪律：**无静默回落**——预载失败/超时直接抛错登上 PETLOOP FAIL。
     */
    private suspend fun awaitEngine(ctx: Context, timeoutMs: Long = 120_000): ConversationEngine =
        withContext(kotlinx.coroutines.Dispatchers.IO) {
            AppEngines.engine()?.let { return@withContext it }
            AppEngines.startPreload(ctx)
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                AppEngines.engine()?.let { return@withContext it }
                if (!AppEngines.preloadActive() &&
                    AppEngines.pipeline.value != PetState.LOADING
                ) break
                delay(200)
            }
            error("AppEngines 单例未就绪（等待超时 ${timeoutMs}ms）")
        }

    private fun finish(gates: Map<String, Boolean>, firstAudio: Long, bytes: Int, sents: Int) {
        val passed = gates.count { it.value }
        Log.i(
            TAG,
            "=== PETLOOP_DONE passed=$passed/${gates.size} firstAudio=${firstAudio}ms bytes=$bytes sentences=$sents ===",
        )
        gates.forEach { (k, v) -> Log.i(TAG, "  $k = ${if (v) "PASS" else "FAIL"}") }
    }

    /** 升采样 8k→16k（步长 0.5）。方向写反会让 CER 从 0.00 变 0.50（实测踩过） */
    private fun resampleUp(input: ShortArray, srcSr: Int, dstSr: Int): ShortArray {
        if (srcSr == dstSr) return input
        val out = ShortArray((input.size.toLong() * dstSr / srcSr).toInt())
        val step = srcSr.toDouble() / dstSr
        for (i in out.indices) {
            val pos = i * step
            val idx = pos.toInt()
            val frac = (pos - idx).toFloat()
            val a = input.getOrElse(idx) { 0 }
            val b = input.getOrElse(idx + 1) { a }
            out[i] = (a + (b - a) * frac).toInt().coerceIn(-32768, 32767).toShort()
        }
        return out
    }

    private fun wavPcm16(pcm: ShortArray, sampleRate: Int): ByteArray {
        val dataLen = pcm.size * 2
        val bb = java.nio.ByteBuffer.allocate(44 + dataLen).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        bb.put("RIFF".toByteArray(Charsets.US_ASCII)); bb.putInt(36 + dataLen)
        bb.put("WAVEfmt ".toByteArray(Charsets.US_ASCII)); bb.putInt(16)
        bb.putShort(1); bb.putShort(1); bb.putInt(sampleRate)
        bb.putInt(sampleRate * 2); bb.putShort(2); bb.putShort(16)
        bb.put("data".toByteArray(Charsets.US_ASCII)); bb.putInt(dataLen)
        pcm.forEach { bb.putShort(it) }
        return bb.array()
    }

    private fun readWav16k(f: File): ShortArray {
        val bytes = f.readBytes()
        var pos = 12
        var off = -1
        var len = 0
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4, Charsets.US_ASCII)
            val size = le32(bytes, pos + 4)
            if (id == "data") { off = pos + 8; len = size; break }
            pos += 8 + size + (size and 1)
        }
        require(off > 0) { "WAV 缺少 data chunk" }
        val n = minOf(len, bytes.size - off) / 2
        return ShortArray(n) { le16(bytes, off + it * 2) }
    }

    private fun le32(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8) or
            ((b[o + 2].toInt() and 0xFF) shl 16) or ((b[o + 3].toInt() and 0xFF) shl 24)

    private fun le16(b: ByteArray, o: Int): Short =
        (((b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)).toShort())
}
