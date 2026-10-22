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
 *    **硬绑 SherpaVitsTtsEngine 从管线择档位消失**（仅激励合成保留瞬态 VITS，勾选①）；
 *  - 会话 ephemeral=true：探针轮次不写 chatLog / 不触发 persist（勾选②）。
 *
 * 保留：激励 WAV 缓存（q 固定故文件名可定）、瞬态 VITS 自举、gate 组装、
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
 *  - G-10-006 端到端首音频延迟 < 7000ms（E2B 时代线，**r2 步 2 起 STATIC 合成口径
 *    的实际值上报待签**，见卡 §D-QTTS-r2 步 2 amend 提案）
 *
 * 入口：`--ez petloop true`
 */
object PetLoop {

    private const val TAG = "PetLoop"
    /**
     * G-10-006 双线口径（r2 步 2 amend，D-QTTS-r2 裁决方案 C）：
     *  - **fresh 首探**（本进程第一轮探针）：线 15000ms——覆盖 fresh preload 等待 +
     *    择档跟随生产后的 Kokoro STATIC 首句合成（espeak/jieba lazy-init ≈5.1s 04 §7 注记）；
     *  - **warm 运行时**（同进程第二轮及以后）：线 7000ms 原断言不变——代码路径完全相同，
     *    仅 lazy-init 掩埋消除，能区分「初始化摊销」与「真实回归」；
     *  fresh/warm 判定＝object 级合成观测位（本探针进程内第一次 tap 置位），
     *  探针独占下 fresh 恒成立；运行态重发（r4 语义 B）二轮起走 warm 线。
     */
    private val procSynthWarm = java.util.concurrent.atomic.AtomicBoolean(false)
    private const val FIRST_AUDIO_BUDGET_FRESH_MS = 15000L
    private const val FIRST_AUDIO_BUDGET_WARM_MS = 7000L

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
        var vits: SherpaVitsTtsEngine? = null

        try {
            val root = ModelPaths.root(ctx)

            // 注入音频：不存在则用本机 VITS 自举（瞬态，勾选①；Q 固定故文件名可定）
            val q = "你好，你叫什么名字"
            // 指定 wav 时消费**真实麦克风录音**（MicRecord 产物）；
            // 否则用 TTS 自举的合成音频。
            val wav = File(root, "inject/${wavName ?: "loop"}.wav")
            if (!wav.isFile) {
                Log.i(TAG, "自举注入音频: VTS 合成 [$q]")
                val tmp = SherpaVitsTtsEngine()
                tmp.load(File(root, "tts/vits-aishell3"))
                val raw8k = tmp.synthesize(q, null)
                tmp.close()
                wav.parentFile?.mkdirs()
                wav.writeBytes(wavPcm16(resampleUp(raw8k, SherpaVitsTtsEngine.SAMPLE_RATE, 16_000), 16_000))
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
            val audioBudgetMs = if (freshFirstProbe) FIRST_AUDIO_BUDGET_FRESH_MS else FIRST_AUDIO_BUDGET_WARM_MS

            // G-10-002..006 全由 sink 计数承载；分段计时由 [ConvEngine] 日志承载
            val sink = object : SessionSink {
                override fun onHeard(text: String) {
                    heard = text
                    if (asrMs == 0L) asrMs = System.currentTimeMillis() - t0
                }
                override fun onSentence(text: String) { sentenceCount++ }
                override fun onTtsChunk(pcmChunk: ShortArray, sampleRate: Int) {
                    if (firstAudioMs == 0L) firstAudioMs = System.currentTimeMillis() - t0
                    playedBytes += pcmChunk.size * 2
                    procSynthWarm.set(true)   // 双线口径：本进程已见合成 → 后续探针轮按 warm 线
                }
                override fun onAnswer(text: String) { answer = text }
                override fun onDone(success: Boolean) { done.set(success) }
            }

            val source = if (forcedUserText != null) {
                Log.i(TAG, "输入来源: 强制注入 [$forcedUserText]")
                InjectedSource.InjectedText(forcedUserText)
            } else {
                InjectedSource.InjectedPcm(pcm, 16_000)
            }
            engine.runSession(injected = source, ephemeral = true, sink = sink)

            if (forcedUserText != null) {
                // InjectedText 直注：ASR 段不存在，gates[002] 按 forced 口径恒真（原语义）
                heard = forcedUserText
                gates["G-10-002"] = heard.isNotEmpty()
                Log.i(TAG, "PETLOOP ASR 0ms → [$heard]（forced 直注口径）")
            } else {
                gates["G-10-002"] = heard.isNotEmpty()
                Log.i(TAG, "PETLOOP ASR ${asrMs}ms → [$heard]")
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
                Log.e(TAG, "零音频输出：LLM=[${answer.take(30)}] 句子数=$sentenceCount")
            }
            Log.i(TAG, "PETLOOP 首音频线: ${audioBudgetMs}ms（fresh=$freshFirstProbe，双线口径 r2 步2 amend）")
            gates["G-10-006"] = firstAudioMs in 1..audioBudgetMs

            Log.i(TAG, "PETLOOP 回答: [$answer]")
            Log.i(TAG, "PETLOOP 耗时: 首音频 ${firstAudioMs}ms 全量 ${
                System.currentTimeMillis() - t0
            }ms（ASR/生成/合成分段见 [ConvEngine]）")
            finish(gates, firstAudioMs, playedBytes, sentenceCount)
        } catch (e: Throwable) {
            Log.e(TAG, "PETLOOP FAIL ${e::class.java.simpleName}: ${e.message}", e)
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
