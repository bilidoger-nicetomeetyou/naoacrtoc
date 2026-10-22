package com.naoacrtoc.app.conversation

import android.content.Context
import com.naoacrtoc.app.engine.AppEngines
import com.naoacrtoc.app.speech.ModelPaths
import com.naoacrtoc.app.speech.SherpaVitsTtsEngine
import com.naoacrtoc.core.pipeline.InjectedSource
import com.naoacrtoc.core.util.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 端到端链路验证 **wrapper**（D-QTTS-r2 步 1：由 275 行平行实现收敛为薄 wrapper）。
 *
 * 为什么需要：VAD 在**无人为说话**的自动化环境下无法稳定触发，无法作为回归门禁。
 * 这里用固定的合成音频走完整条链路（覆盖除麦克风/VAD 阈值调参之外的全部逻辑）
 * —— 但链路本体收敛到 [ConversationEngine.runSession]（AppEngines 单例，N-2 双实例消除）：
 *
 *   激励合成（瞬态 VITS，勾选①）→ engine.runSession(InjectedPcm, ephemeral=true)
 *   → [生产引擎内] ASR → LLM 流式 → 句切分 → TTS（跟随生产择档）→ STATIC 播放
 *
 *  - ephemeral=true（勾选②）：探针轮次不写 chatLog / 不触发 AppEngines persist，
 *    不进引擎轮记忆（prompt 上下文空历史，与旧实现「每次空历史」等价）；
 *  - 日志串兼容：TAG `InjectConv` 与摘要行（== 完整链路完成 == / 输入 / 输出 / 切分 / 首音频）
 *    原样保留；ASR/LLM/TTS 分段计时改由 [ConvEngine] 产线日志承载（架构收敛的既明变更）；
 *  - 失败口径：heard 空 / 引擎未就绪 / 生成中断 → false，**无静默回落**（A4 纪律）。
 */
class InjectedConversation(
    private val context: Context,
) {
    private val _state = MutableStateFlow("IDLE")
    val state = _state.asStateFlow()

    suspend fun run(question: String = "你好，你叫什么名字"): Boolean = withContext(Dispatchers.IO) {
        val root = ModelPaths.root(context)
        // 音频文件名带上问题的哈希：否则换问题时会复用上一条注入音频，
        // 表面上"ASR 听了新问题"，其实还是旧音频（实测踩过）。
        val qHash = question.hashCode().toUInt().toString(16)
        val wav = File(root, "inject/q-$qHash.wav")
        var vits: SherpaVitsTtsEngine? = null

        try {
            _state.value = "LOADING"
            // 0) 单例引擎获取：幂等预载 + 就绪等待（探针独占跳过了 MainActivity 侧预载，这里补齐）
            val engine = awaitEngine()
            if (engine.isBusy()) {
                AppLog.w(TAG, "生产会话进行中（state=${engine.state.value}），注入会话拒绝（无静默回落）")
                _state.value = "ERROR"
                return@withContext false
            }

            // 1) 激励音频（16k）：q-hash 缓存命中即用；缺失则瞬态 VITS 自举合成（勾选①）。
            //    VITS aishell3 输出 8k，ASR 要求 16k —— 必须升采样（步长 0.5），
            //    方向写反会把 CER 从 0.00 打到 0.50（实测踩过，ADR-004）。
            val pcm: ShortArray = if (wav.isFile) {
                readWavPcm16(wav)
            } else {
                AppLog.i(TAG, "自举注入音频：VTS 合成 [$question]")
                val v = SherpaVitsTtsEngine().also {
                    it.attach(context)
                    it.load(File(root, "tts/vits-aishell3"))
                }
                vits = v
                val raw = v.synthesize(question, null)
                if (raw.isEmpty()) {
                    AppLog.e(TAG, "VITS 合成失败，无法自举注入音频")
                    return@withContext false
                }
                val up = resampleUp(raw, SherpaVitsTtsEngine.SAMPLE_RATE, TARGET_SR)
                wav.parentFile?.mkdirs()
                wav.writeBytes(wavPcm16(up, TARGET_SR))
                AppLog.i(TAG, "已生成 ${wav.absolutePath} ${up.size} 采样")
                // 瞬态释放：激励合成完即收（load→synthesize→release，裁决勾选①）
                v.close()
                vits = null
                up
            }
            AppLog.i(TAG, "注入音频 ${wav.name}: ${pcm.size} 采样 (${"%.2f".format(pcm.size / TARGET_SR.toDouble())}s)")

            // 2) 计数 sink：事件从单例引擎会话路由（SessionSink 抑制生产回调 → 不落盘/不惊动桌宠）
            _state.value = "SESSION"
            val t0 = System.currentTimeMillis()
            var heard = ""
            var answer = ""
            var firstAudioMs = 0L
            var chunkSamples = 0L
            var sents = 0
            val sink = object : SessionSink {
                override fun onHeard(text: String) { heard = text }
                override fun onSentence(text: String) { sents++ }
                override fun onTtsChunk(pcmChunk: ShortArray, sampleRate: Int) {
                    if (firstAudioMs == 0L) firstAudioMs = System.currentTimeMillis() - t0
                    chunkSamples += pcmChunk.size
                }
                override fun onAnswer(text: String) { answer = text }
            }
            engine.runSession(
                injected = InjectedSource.InjectedPcm(pcm, TARGET_SR),
                ephemeral = true,
                sink = sink,
            )
            if (heard.isEmpty()) {
                AppLog.w(TAG, "注入 ASR 空结果（激励音频未被识别）")
                _state.value = "ERROR"
                return@withContext false
            }

            // 3) 摘要日志（日志串兼容）
            _state.value = "DONE"
            AppLog.i(TAG, "== 完整链路完成 ==")
            AppLog.i(TAG, "输入: [$heard]")
            AppLog.i(TAG, "输出: [$answer]")
            AppLog.i(TAG, "切分: $sents 句 | 音频总长 ${"%.2f".format(chunkSamples / TARGET_SR.toDouble())}s")
            AppLog.i(TAG, "耗时: 总 ${System.currentTimeMillis() - t0}ms | 首音频 ${firstAudioMs}ms（分段见 [ConvEngine]）")
            answer.isNotBlank()
        } catch (e: Throwable) {
            AppLog.e(TAG, "FAIL ${e::class.java.simpleName}: ${e.message}")
            _state.value = "ERROR"
            false
        } finally {
            runCatching { vits?.close() }   // 兜底释放瞬态激励合成器（正常路径已 close）
        }
    }

    /**
     * 单例引擎等待：幂等预载（engine 已活则为 no-op）+ 就绪轮询。
     * 纪律（A4）：**无静默回落**——预载失败/超时直接抛错登上 wrapper FAIL，绝不自建第二套引擎。
     */
    private suspend fun awaitEngine(timeoutMs: Long = 120_000): ConversationEngine {
        AppEngines.engine()?.let { return it }
        AppEngines.startPreload(context)
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            AppEngines.engine()?.let { return it }
            // 预载已退出且引擎仍空 → 失败（配合 AppEngines「预加载失败」日志）
            if (!AppEngines.preloadActive() &&
                AppEngines.pipeline.value != com.naoacrtoc.core.pipeline.PetState.LOADING
            ) break
            delay(200)
        }
        error("AppEngines 单例未就绪（等待超时 ${timeoutMs}ms）")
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
