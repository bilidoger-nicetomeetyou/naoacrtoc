package com.naoacrtoc.app.pet

import com.naoacrtoc.app.settings.Prefs
import com.naoacrtoc.app.speech.ModelInstaller
import androidx.activity.ComponentActivity
import android.content.Context
import android.util.Log
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.naoacrtoc.app.audio.MicCapture
import com.naoacrtoc.app.audio.VoicePlayer
import com.naoacrtoc.app.conversation.ConversationEngine
import com.naoacrtoc.app.llm.LlamaLlmPort
import com.naoacrtoc.app.speech.SherpaAsrEngine
import com.naoacrtoc.app.speech.SherpaVitsTtsEngine
import com.naoacrtoc.app.speech.SpeechSelfTest
import com.naoacrtoc.app.speech.StreamingSynthesizer
import com.naoacrtoc.core.pipeline.PetPromptBuilder
import com.naoacrtoc.core.pipeline.PetState
import com.naoacrtoc.core.pipeline.SentenceSplitter
import com.naoacrtoc.core.pipeline.Turn
import com.naoacrtoc.core.speech.EnergyVad
import com.naoacrtoc.core.speech.TtsEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs

/**
 * 完整闭环门禁（无需真人说话）。
 *
 * 目标：验证「输入音频 → ASR → LLM → 句级流水线 → TTS → 实际写入 AudioTrack」
 * 整条链路，而不只是各零件单测通过。
 *
 * 与 [ConversationEngine] 的差异：把**麦克风**替换成注入音频源，
 * 但**其余环节完全复用生产代码路径**（同一个 ConversationEngine 无法注入
 * 音频源，故此处逐环节复用生产类并保持相同调用顺序）。
 *
 * 之所以必须自动化：真人说话的闭环测试不可复现、无法作为门禁。
 *
 * 断言（结尾打印 PETLOOP_* 标记，供 grep）：
 *  - G-10-001 引擎加载成功
 *  - G-10-002 ASR 识别出非空文本
 *  - G-10-003 LLM 产出非空回答
 *  - G-10-004 句级切分产出 ≥1 句
 *  - G-10-005 TTS 实际写入 AudioTrack（有播放字节数）
 *  - G-10-006 端到端首音频延迟 < 7000ms（ADR-014 记录；E2B 时代历史值，
 *    现主模型 LFM2.5-230M 实测 1.5-2.0s，断言自足，不回收重签）
 *
 * 入口：`--ez petloop true`
 */
object PetLoop {

    private const val TAG = "PetLoop"

    /**
     * @param wavName 消费哪个音频（null = 用 TTS 自举）
     * @param forcedUserText 非空时**跳过 ASR**，直接把该文本当作识别结果，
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
        val scope = CoroutineScope(Dispatchers.IO)

        // probeExclusive 会话不起 PetService → installIfNeeded 需探针自保执行
        // （ADR-013 的「首次启动自解压」语义必须与启动入口无关；幂等，已装则 0 开销）
        runCatching { ModelInstaller.installIfNeeded(ctx) }

        val gates = LinkedHashMap<String, Boolean>()
        var heard = ""
        var answer = ""
        var firstAudioMs = 0L
        var playedBytes = 0
        var sentenceCount = 0

        val root = SpeechSelfTest.root(ctx)
        val asrDir = SpeechSelfTest.asrDir(ctx)
        val ttsDir = File(root, "tts/vits-aishell3")
        val llmDir = File(root, "llm")

        // 注入音频：不存在则用本机 VITS 自举（与 InjectedConversation 同思路）
        val q = "你好，你叫什么名字"
        // 指定 wav 时消费**真实麦克风录音**（MicRecord 产物）；
        // 否则用 TTS 自举的合成音频。
        val wav = File(root, "inject/${wavName ?: "loop"}.wav")
        var asr: SherpaAsrEngine? = null
        var vits: SherpaVitsTtsEngine? = null
        var llm: LlamaLlmPort? = null
        try {
            if (!wav.isFile) {
                Log.i(TAG, "自举注入音频: VTS 合成 [$q]")
                val tmp = SherpaVitsTtsEngine()
                tmp.load(ttsDir)
                val raw8k = tmp.synthesize(q, null)
                tmp.close()
                wav.parentFile?.mkdirs()
                wav.writeBytes(wavPcm16(resampleUp(raw8k, SherpaVitsTtsEngine.SAMPLE_RATE, 16_000), 16_000))
            }
            val pcm = readWav16k(wav)
            Log.i(TAG, "注入音频 ${pcm.size} 采样 (${"%.2f".format(pcm.size / 16000.0)}s)")

            // G-10-001 引擎加载
            asr = SherpaAsrEngine().also { it.load(asrDir) }
            val vits = SherpaVitsTtsEngine()
            vits.attach(ctx)
            vits.load(ttsDir)
            val effName = Prefs.modelSourceName(ctx) ?: ModelInstaller.LLM_GGUF
            val style = ModelInstaller.promptStyleFor(effName)
            val sel = Prefs.openSelectedModel(ctx)
            llm = LlamaLlmPort(
                llmDir,
                nCtx = Prefs.nCtx(ctx),
                nThreads = Prefs.nThreads(ctx),
                ggufOverride = sel.first,
                nameHint = effName,
            ).also { it.ensureLoaded() }
            sel.second?.invoke()
            val prompt = PetPromptBuilder(style = style, noThink = style == "qwen")
            // 预热：与生产路径保持一致（PetService.init 也调 warmUp）。
            // 不预热的话首轮 prefill 是 2624ms，首音频直接冲到 5.3s。
            llm?.warmUp(prompt)
            gates["G-10-001"] = true
            Log.i(TAG, "PETLOOP 引擎就绪")

            // G-10-002 ASR（走生产调用顺序：整段 accept → finish）
            // forcedUserText 非空时跳过 ASR，复现真实退化输入
            val t0 = System.currentTimeMillis()
            heard = if (forcedUserText != null) forcedUserText else {
                asr.accept(pcm); asr.finish().trim()
            }
            val asrMs = System.currentTimeMillis() - t0
            gates["G-10-002"] = heard.isNotEmpty()
            Log.i(TAG, "PETLOOP ASR ${asrMs}ms → [$heard]")
            if (heard.isEmpty()) { finish(gates, 0, 0, 0); return }

            // G-10-003 + 004 + 005 LLM 流式 + 句级切分 + 流式 TTS 实际播放
            val player = VoicePlayer()
            val sentences = Channel<String>(Channel.BUFFERED)
            val llmOut = StringBuilder()
            val history = ArrayDeque<Turn>()
            val p = prompt.build(heard, history.toList())
            val splitter = SentenceSplitter()

            val ttsT0 = System.currentTimeMillis()
            var synthMs = 0L
            val synthJob = CoroutineScope(Dispatchers.IO).launch {
                var track: android.media.AudioTrack? = null
                var pending = ArrayList<ShortArray>(8)
                var totalSamples = 0
                for (s in sentences) {
                    if (s.isBlank()) continue
                    sentenceCount++
                    val st = System.currentTimeMillis()
                    val chunks = ArrayList<ShortArray>(8)
                    var sr = SherpaVitsTtsEngine.SAMPLE_RATE
                    StreamingSynthesizer(vits.raw()!!).synthesize(s, 0, 1.0f,
                        onFirstChunk = { c, r ->
                            sr = r
                            chunks.add(toShort(c))
                            if (firstAudioMs == 0L) firstAudioMs = System.currentTimeMillis() - ttsT0
                        },
                        onChunk = { c, _ -> chunks.add(toShort(c)) },
                    )
                    synthMs += System.currentTimeMillis() - st
                    val merged = mergeChunks(chunks)
                    totalSamples += merged.size
                    // 真实写入 AudioTrack（闭环的最后一段）
                    // 播放前申请音频焦点：与生产路径对齐。
                    // 实测（AudioFlinger AT 轨道历史）：不持有焦点的轨道
                    // 主增益停在 -inf dB —— 即「写入成功但数学无声」；
                    // 持有焦点的轨道被框架补到流音量（实测 -20dB，可闻）。
                    player.requestFocus(activity)
                    // 升采样到 16k（避开 OnePlus 8k DIRECT 路由，见 PcmResample）
                    val upSr = if (sr <= 16000) 16000 else sr
                    val up = com.naoacrtoc.core.util.PcmResample.linearShort(merged, sr, upSr)
                    val t = player.beginStream(upSr)
                    track = t
                    t.write(up, 0, up.size)
                    player.kick()
                    pending.clear()
                    playedBytes += up.size * 2
                    Log.i(TAG, "PETLOOP 第${sentenceCount}句 已写入AudioTrack ${up.size}样本(${upSr}Hz) [${s.take(20)}]")
                    // 等播完再放下一句，避免叠音
                    delay(up.size * 1000L / upSr)
                    player.stop()
                    player.releaseFocus(activity)
                    track = null
                }
                Log.i(TAG, "PETLOOP TTS 共播放 ${totalSamples} 样本")
            }

            val g0 = System.currentTimeMillis()
            answer = if (forceEmptyLlm) {
                Log.w(TAG, "PETLOOP 强制 LLM 返回空，验证兜底路径")
                ""   // 不 push 任何句子 → 复现「没有句子进入 TTS 队列」
            } else llm.chat(heard, history.toList(), p).collect { token ->
                llmOut.append(token)
                splitter.push(token)?.let { sentences.trySend(it) }
            }
            val genMs = System.currentTimeMillis() - g0
            splitter.finish()?.let { sentences.trySend(it) }

            // 与生产管道一致：兜底必须在 close 之前入队，否则不会被朗读
            var finalOut = answer
            if (finalOut.isBlank()) {
                Log.w(TAG, "LLM 返回空，使用兜底回答并朗读")
                sentences.trySend(com.naoacrtoc.app.llm.LlamaLlmPort.FALLBACK_ANSWER)
                finalOut = com.naoacrtoc.app.llm.LlamaLlmPort.FALLBACK_ANSWER
            }

            sentences.close()
            synthJob.join()
            val totalMs = System.currentTimeMillis() - ttsT0

            gates["G-10-003"] = answer.isNotEmpty()
            if (forcedUserText != null) Log.i(TAG, "输入来源: 强制注入 [$forcedUserText]")
            gates["G-10-004"] = sentenceCount >= 1
            // G-10-005:必须有音频实际写入 AudioTrack。
            // 这是「在听→思考→待机但没有声音」的判据：即使 LLM 退化返回空，
            // 兜底句子也必须被朗读（修复前兜底发生在 synthJob.join() 之后，
            // 从未被消费 → 有回答文本但零音频）。
            gates["G-10-005"] = playedBytes > 0
            if (playedBytes == 0) {
                Log.e(TAG, "零音频输出：LLM=[${answer.take(30)}] 句子数=$sentenceCount")
            }
            gates["G-10-006"] = firstAudioMs in 1..7000

            Log.i(TAG, "PETLOOP 回答: [$finalOut]")
            Log.i(TAG, "PETLOOP 耗时: 生成 ${genMs}ms 合成 ${synthMs}ms 首音频 ${firstAudioMs}ms 全量 ${totalMs}ms")
            finish(gates, firstAudioMs, playedBytes, sentenceCount)
        } catch (e: Throwable) {
            Log.e(TAG, "PETLOOP FAIL ${e::class.java.simpleName}: ${e.message}", e)
            finish(gates, firstAudioMs, playedBytes, sentenceCount)
        } finally {
            runCatching { asr?.close() }
            runCatching { vits?.close() }
            runCatching { llm?.release() }
        }
    }

    private fun finish(gates: Map<String, Boolean>, firstAudio: Long, bytes: Int, sents: Int) {
        val passed = gates.count { it.value }
        Log.i(
            TAG,
            "=== PETLOOP_DONE passed=$passed/${gates.size} firstAudio=${firstAudio}ms bytes=$bytes sentences=$sents ===",
        )
        gates.forEach { (k, v) -> Log.i(TAG, "  $k = ${if (v) "PASS" else "FAIL"}") }
    }

    private fun mergeChunks(chunks: List<ShortArray>): ShortArray {
        if (chunks.isEmpty()) return ShortArray(0)
        val total = chunks.sumOf { it.size }
        val out = ShortArray(total)
        var off = 0
        for (c in chunks) { c.copyInto(out, off); off += c.size }
        return out
    }

    private fun toShort(f: FloatArray): ShortArray {
        var peak = 0f
        for (v in f) { val a = abs(v); if (a > peak) peak = a }
        val gain = if (peak > 0f) 0.95f / peak else 1f
        return ShortArray(f.size) {
            (f[it] * gain * 32767f).toInt().coerceIn(-32768, 32767).toShort()
        }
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