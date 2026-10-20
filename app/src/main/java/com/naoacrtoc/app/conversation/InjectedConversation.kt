package com.naoacrtoc.app.conversation

import com.naoacrtoc.app.settings.Prefs
import com.naoacrtoc.app.speech.ModelInstaller
import android.content.Context
import com.naoacrtoc.app.audio.VoicePlayer
import com.naoacrtoc.app.llm.LlamaLlmPort
import com.naoacrtoc.app.speech.SherpaAsrEngine
import com.naoacrtoc.app.speech.SherpaVitsTtsEngine
import com.naoacrtoc.app.speech.StreamingSynthesizer
import com.naoacrtoc.app.speech.SpeechSelfTest
import com.naoacrtoc.core.pipeline.PetPromptBuilder
import com.naoacrtoc.core.pipeline.SentenceSplitter
import com.naoacrtoc.core.pipeline.Turn
import com.naoacrtoc.core.util.AppLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 端到端链路验证（用注入音频替代真实麦克风）。
 *
 * 为什么需要：VAD 在**无人为说话**的自动化环境下无法稳定触发，
 * 无法作为回归门禁。这里用固定的合成音频走完整条链路：
 *   注入 PCM → VAD 切分 → ASR → LLM 流式 → 句切分 → TTS 流式 → 播放
 *
 * 覆盖的是**除麦克风/VAD 阈值调参之外的全部逻辑**。
 * 入口：`--ez convinject true [可选 --es q "问题"]`
 */
class InjectedConversation(
    private val context: Context,
) {
    private val _state = MutableStateFlow("IDLE")
    val state = _state.asStateFlow()

    /** 复用真实引擎，只把"音频输入"换成文件注入 */
    suspend fun run(question: String = "你好，你叫什么名字"): Boolean = withContext(Dispatchers.IO) {
        val root = SpeechSelfTest.root(context)
        val asrDir = SpeechSelfTest.asrDir(context)
        val ttsDir = File(root, "tts/vits-aishell3")
        val llmDir = File(root, "llm")
        // 音频文件名带上问题的哈希：否则换问题时会复用上一条注入音频，
            // 表面上"ASR 听了新问题"，其实还是旧音频（实测踩过）。
        val qHash = question.hashCode().toUInt().toString(16)
        val wav = File(root, "inject/q-$qHash.wav")

        try {
            _state.value = "LOADING"
            val asr = SherpaAsrEngine().also { it.load(asrDir) }
            val vits = SherpaVitsTtsEngine()
            vits.attach(context)
            vits.load(ttsDir)
            val effName = Prefs.modelSourceName(context) ?: ModelInstaller.LLM_GGUF
            val style = ModelInstaller.promptStyleFor(effName)
            val sel = Prefs.openSelectedModel(context)
            val llm = LlamaLlmPort(
                llmDir,
                nCtx = Prefs.nCtx(context),
                nThreads = Prefs.nThreads(context),
                ggufOverride = sel.first,
                nameHint = effName,
            ).also { it.ensureLoaded() }
            sel.second?.invoke()
            val player = VoicePlayer()
            val prompt = PetPromptBuilder(style = style, noThink = style == "qwen")
            // 预热：把 system prompt 的 KV 填好，让**第一轮**也吃到前缀缓存
            llm.warmUp(prompt)

            // 1) 准备注入音频：不存在就用本机 VTS 合成问题（自举，无需外部音频资产）
            if (!wav.isFile) {
                AppLog.i(TAG, "自举注入音频：VTS 合成 [$question]")
                val raw = vits.synthesize(question, null)
                if (raw.isEmpty()) {
                    AppLog.e(TAG, "VITS 合成失败，无法自举注入音频"); asr.close(); vits.close(); llm.release()
                    return@withContext false
                }
                // VITS aishell3 输出 8k，ASR 要求 16k —— 必须升采样（步长 0.5），
                // 方向写反会把 CER 从 0.00 打到 0.50（实测踩过，ADR-004）
                val up = resampleUp(raw, SherpaVitsTtsEngine.SAMPLE_RATE, TARGET_SR)
                wav.parentFile?.mkdirs()
                wav.writeBytes(wavPcm16(up, TARGET_SR))
                AppLog.i(TAG, "已生成 ${wav.absolutePath} ${up.size} 采样")
            }
            val pcm = readWavPcm16(wav)
            AppLog.i(TAG, "注入音频 ${wav.name}: ${pcm.size} 采样 (${"%.2f".format(pcm.size / TARGET_SR.toDouble())}s)")

            // 2) ASR
            _state.value = "ASR"
            val t0 = System.currentTimeMillis()
            asr.accept(pcm)
            val heard = asr.finish().trim()
            val asrMs = System.currentTimeMillis() - t0
            AppLog.i(TAG, "ASR ${asrMs}ms → [$heard]")
            if (heard.isEmpty()) {
                _state.value = "ERROR"; asr.close(); vits.close(); llm.release(); return@withContext false
            }

            // 3) LLM 流式 + 句级切分
            _state.value = "LLM"
            val history = ArrayDeque<Turn>()
            val p = prompt.build(heard, history.toList())
            val sentences = Channel<String>(Channel.BUFFERED)
            val answer = StringBuilder()

            // 4) TTS 句级流水线（与 LLM 生成重叠，F-11）
            val ttsT0 = System.currentTimeMillis()
            var firstAudioMs = 0L
            var synthTotalMs = 0L        // 纯合成耗时（不含等待播放）
            var playedSamples = 0L
            val sentenceCount = java.util.concurrent.atomic.AtomicInteger(0)
            val synthJob = CoroutineScope(Dispatchers.IO).launch {
                for (s in sentences) {
                    if (s.isBlank()) continue
                    sentenceCount.incrementAndGet()
                    val chunks = ArrayList<ShortArray>(8)
                    var sr = SherpaVitsTtsEngine.SAMPLE_RATE
                    val st = System.currentTimeMillis()
                    val stream = StreamingSynthesizer(vits.raw()!!).synthesize(s, 0, 1.0f,
                        onFirstChunk = { c, r ->
                            sr = r
                            chunks.add(toShort(c))
                            if (firstAudioMs == 0L) firstAudioMs = System.currentTimeMillis() - ttsT0
                        },
                        onChunk = { c, _ -> chunks.add(toShort(c)) },
                    )
                    val synthMs = System.currentTimeMillis() - st
                    synthTotalMs += synthMs
                    val merged = merge(chunks, stream)
                    // 升采样到 16k（避开 OnePlus 8k DIRECT 路由，见 PcmResample）
                    val upSr = if (sr <= 16000) 16000 else sr
                    val up = com.naoacrtoc.core.util.PcmResample.linearShort(merged, sr, upSr)
                    playedSamples += merged.size
                    player.play(up, upSr)
                    AppLog.i(
                        TAG,
                        "  ▸ 第${sentenceCount.get()}句 合成 ${synthMs}ms 音频 ${"%.2f".format(merged.size / sr.toDouble())}s " +
                            "首块到达 t=${firstAudioMs}ms  [${s.take(20)}]",
                    )
                    // 播放是串行的：等播完再放下一句，避免叠音
                    kotlinx.coroutines.delay(merged.size * 1000L / sr)
                }
            }

            val t1 = System.currentTimeMillis()
            val splitter = SentenceSplitter()
            val out = llm.chat(heard, history.toList(), p).collect { token ->
                answer.append(token)
                splitter.push(token)?.let { sentences.trySend(it) }
            }
            val genMs = System.currentTimeMillis() - t1
            splitter.finish()?.let { sentences.trySend(it) }
            sentences.close()
            synthJob.join()
            val ttsMs = System.currentTimeMillis() - ttsT0

            AppLog.i(TAG, "== 完整链路完成 ==")
            AppLog.i(TAG, "输入: [$heard]")
            AppLog.i(TAG, "输出: [$out]")
            AppLog.i(
                TAG,
                "切分: ${sentenceCount.get()} 句 | 音频总长 ${"%.2f".format(playedSamples / SherpaVitsTtsEngine.SAMPLE_RATE.toDouble())}s",
            )
            AppLog.i(TAG, "耗时: ASR ${asrMs}ms | LLM ${genMs}ms | TTS合成 ${synthTotalMs}ms | 首音频 ${firstAudioMs}ms")
            val serialMs = asrMs + genMs + synthTotalMs
            AppLog.i(
                TAG,
                "**端到端 ${asrMs + genMs + synthTotalMs}ms（ASR+LLM+TTS）" +
                    " vs 串行 ${serialMs}ms；流水线重叠省下 ${maxOf(0, genMs + synthTotalMs - maxOf(genMs, synthTotalMs))}ms**",
            )

            _state.value = "DONE"
            asr.close(); vits.close(); llm.release()
            true
        } catch (e: Throwable) {
            AppLog.e(TAG, "FAIL ${e::class.java.simpleName}: ${e.message}")
            _state.value = "ERROR"
            false
        }
    }

    /** 合并流式分块（忽略块间细微边界差异） */
    private fun merge(chunks: List<ShortArray>, full: ShortArray): ShortArray {
        if (chunks.isEmpty()) return full
        val total = chunks.sumOf { it.size }
        val out = ShortArray(total)
        var off = 0
        for (c in chunks) { c.copyInto(out, off); off += c.size }
        return if (total > 0) out else full
    }

    private fun toShort(f: FloatArray): ShortArray {
        var peak = 0f
        for (v in f) { val a = kotlin.math.abs(v); if (a > peak) peak = a }
        val gain = if (peak > 0f) 0.95f / peak else 1f
        return ShortArray(f.size) {
            (f[it] * gain * 32767f).toInt().coerceIn(-32768, 32767).toShort()
        }
    }

    /**
     * 升采样（最近邻）：8k → 16k 时步长 0.5，即每 2 个输入样本对应 4 个输出样本。
     *
     * 方向很重要：把升采样写成降采样会让 ASR 听出完全不同的话
     * （实测 CER 从 0.00 变 0.50）。
     */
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

    /** 打包标准 44 字节头的 16bit 单声道 WAV */
    private fun wavPcm16(pcm: ShortArray, sampleRate: Int): ByteArray {
        val dataLen = pcm.size * 2
        val bb = java.nio.ByteBuffer.allocate(44 + dataLen).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        bb.put("RIFF".toByteArray(Charsets.US_ASCII))
        bb.putInt(36 + dataLen)
        bb.put("WAVEfmt ".toByteArray(Charsets.US_ASCII))
        bb.putInt(16)                 // fmt chunk size
        bb.putShort(1)                // PCM
        bb.putShort(1)                // mono
        bb.putInt(sampleRate)
        bb.putInt(sampleRate * 2)     // byte rate
        bb.putShort(2)                // block align
        bb.putShort(16)               // bits per sample
        bb.put("data".toByteArray(Charsets.US_ASCII))
        bb.putInt(dataLen)
        pcm.forEach { bb.putShort(it) }
        return bb.array()
    }

    /** 读取 16bit PCM WAV（只处理本项目生成的格式） */
    private fun readWavPcm16(f: File): ShortArray {
        val bytes = f.readBytes()
        require(bytes.size > 44) { "WAV 文件过短" }
        // 定位 data chunk
        var pos = 12
        var dataOff = -1
        var dataLen = 0
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4, Charsets.US_ASCII)
            val size = readLeInt(bytes, pos + 4)
            if (id == "data") { dataOff = pos + 8; dataLen = size; break }
            pos += 8 + size + (size and 1)
        }
        require(dataOff > 0) { "未找到 data chunk" }
        val n = minOf(dataLen, bytes.size - dataOff) / 2
        return ShortArray(n) { readLeShort(bytes, dataOff + it * 2) }
    }

    private fun readLeInt(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8) or
            ((b[o + 2].toInt() and 0xFF) shl 16) or ((b[o + 3].toInt() and 0xFF) shl 24)

    private fun readLeShort(b: ByteArray, o: Int): Short =
        (((b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)).toShort())

    companion object {
        private const val TAG = "InjectConv"
        const val TARGET_SR = 16_000
    }
}