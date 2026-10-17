package com.naoacrtoc.app.conversation

import android.content.Context
import com.naoacrtoc.app.audio.MicCapture
import com.naoacrtoc.app.audio.VoicePlayer
import com.naoacrtoc.app.llm.LlamaLlmPort
import com.naoacrtoc.app.speech.SherpaAsrEngine
import com.naoacrtoc.app.speech.SherpaKokoroTtsEngine
import com.naoacrtoc.app.speech.SherpaVitsTtsEngine
import com.naoacrtoc.app.speech.StreamingSynthesizer
import com.naoacrtoc.app.speech.SpeechSelfTest
import com.naoacrtoc.core.pipeline.PetPromptBuilder
import com.naoacrtoc.core.pipeline.PetState
import com.naoacrtoc.core.pipeline.Turn
import com.naoacrtoc.core.speech.EnergyVad
import com.naoacrtoc.core.speech.TtsEngine
import com.naoacrtoc.core.util.AppLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 实时语音对话循环。
 *
 * 完整链路（全部离线）：
 *   麦克风 → VAD → ASR → LLM(流式) → 句级切分 → TTS(流式) → 扬声器
 *
 * 关键设计（ADR-011 / F-11）：
 *  - **句级流水线**：第 1 句一到就送 TTS，此时 LLM 仍在生成后续 token
 *  - **流式合成**：TTS 用 generateWithCallback，边合成边喂 AudioTrack
 *  - LLM 的 token 回调只入队（Channel），由独立的合成协程消费
 *
 * 线程（ADR-002 / F-04）：
 *  - 本类运行在传入的 scope（IO）
 *  - LLM 由 LlamaLlmPort 内部串行化
 *  - TTS 合成与播放在同一协程内串行，但与 LLM 生成**并发**
 */
class ConversationEngine(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onState: (PetState) -> Unit,
    private val onHeard: (String) -> Unit,
    private val onAnswer: (String) -> Unit,
) {
    private val _state = MutableStateFlow(PetState.IDLE)
    val state: StateFlow<PetState> = _state.asStateFlow()

    private val mic = MicCapture()
    private val player = VoicePlayer()
    private val vad = EnergyVad()

    private var asr: SherpaAsrEngine? = null
    private var tts: TtsEngine? = null
    private var rawTts: com.k2fsa.sherpa.onnx.OfflineTts? = null
    private var llm: LlamaLlmPort? = null
    private var prompt = PetPromptBuilder()

    private val history = ArrayDeque<Turn>()
    private var sessionJob: Job? = null

    /** 录音缓冲 */
    private var recordBuf = ArrayList<ShortArray>(64)

    private fun setState(s: PetState) {
        _state.value = s
        onState(s)
    }

    /** 初始化引擎。模型缺失会显式失败（F-02）。 */
    suspend fun init(): Boolean = withContext(Dispatchers.IO) {
        val root = SpeechSelfTest.root(context)
        return@withContext try {
            val asrDir = SpeechSelfTest.asrDir(context)
            val ttsDir = File(root, "tts/vits-aishell3")
            val llmDir = File(root, "llm")

            asr = SherpaAsrEngine().also { it.load(asrDir) }
            val vits = SherpaVitsTtsEngine()
            vits.load(ttsDir)
            tts = vits
            rawTts = vits.raw()
            llm = LlamaLlmPort(llmDir).also {
                it.ensureLoaded()
                it.warmUp(prompt)
            }

            AppLog.i(TAG, "全部引擎就绪")
            true
        } catch (e: Throwable) {
            AppLog.e(TAG, "引擎初始化失败: ${e::class.java.simpleName}: ${e.message}")
            setState(PetState.ERROR)
            false
        }
    }

    /** 开始一轮对话：持续录音直到用户停止说话。 */
    fun startListening() {
        if (_state.value == PetState.SPEAKING) return   // 播放中不重复触发
        sessionJob?.cancel()
        sessionJob = scope.launch { runSession() }
    }

    private suspend fun runSession() {
        val asrEngine = asr ?: run { setState(PetState.ERROR); return }
        val ttsEngine = tts ?: run { setState(PetState.ERROR); return }
        val llmPort = llm ?: run { setState(PetState.ERROR); return }

        try {
            setState(PetState.LISTENING)
            asrEngine.reset()
            vad.reset()
            recordBuf.clear()

            // 阶段 1：录音直到静音 hold 结束
            val finished = kotlinx.coroutines.suspendCancellableCoroutine { cont ->
                cont.invokeOnCancellation { mic.stop() }
                val ok = mic.start { frame ->
                    if (vad.isSpeech(frame)) {
                        recordBuf.add(frame)
                    } else if (recordBuf.isNotEmpty()) {
                        // 静音期间仍在喂 VAD，直到超过 hold 才结束
                    }
                }
                if (!ok) {
                    cont.resume(false) {}
                    return@suspendCancellableCoroutine
                }
                // 独立协程监视静音时长。
                // 起始留一段"等待起音"窗口：否则 VAD 尚未适应环境噪声时
                // 会把开头几百毫秒误判为静音，导致第一句直接被截断（实测踩过）。
                var silentMs = 0
                val startedMs = System.currentTimeMillis()
                scope.launch {
                    while (cont.isActive) {
                        kotlinx.coroutines.delay(20)
                        silentMs = if (vad.isSpeechActive) 0 else silentMs + 20
                        val elapsed = System.currentTimeMillis() - startedMs
                        val hasSpeech = recordBuf.isNotEmpty()
                        // 起音前需要至少 1.2s 的窗口；起音后连续静音 900ms 才算说完
                        val ready = elapsed >= 1200
                        if (ready && hasSpeech && silentMs >= 900) {
                            cont.resume(true) {}
                            return@launch
                        }
                        if (ready && elapsed >= 12_000) {   // 最多录 12s
                            cont.resume(hasSpeech) {}
                            return@launch
                        }
                    }
                }
            }
            mic.stop()
            if (!finished || recordBuf.isEmpty()) {
                AppLog.w(TAG, "未采集到有效语音")
                setState(PetState.IDLE)
                return
            }

            // 阶段 2：ASR
            val total = recordBuf.fold(0) { a, b -> a + b.size }
            val pcm = ShortArray(total)
            var off = 0
            for (f in recordBuf) { f.copyInto(pcm, off); off += f.size }
            recordBuf.clear()

            asrEngine.accept(pcm)
            val text = asrEngine.finish().trim()
            if (text.isEmpty()) {
                AppLog.w(TAG, "ASR 空结果")
                setState(PetState.IDLE)
                return
            }
            onHeard(text)
            AppLog.i(TAG, "识别: [$text] (${pcm.size / 16000.0}s)")

            // 阶段 3：LLM 流式生成 + 句级 TTS 流水线
            setState(PetState.THINKING)
            val sentences = Channel<String>(Channel.BUFFERED)
            val llmText = StringBuilder()

            val synthJob = scope.launch {
                for (sentence in sentences) {
                    if (sentence.isBlank()) continue
                    synthesizeAndPlay(ttsEngine, rawTts, sentence)
                }
            }

            val splitter = com.naoacrtoc.core.pipeline.SentenceSplitter()
            val p = prompt.build(text, history.toList())
            // LlamaBridge 的 token 回调非挂起 → 这里用收集式，逐句处理
            val answer = llmPort.chat(text, history.toList(), p).collect { token ->
                llmText.append(token)
                splitter.push(token)?.let { sentences.trySend(it) }
            }
            splitter.finish()?.let { sentences.trySend(it) }
            sentences.close()
            synthJob.join()

            onAnswer(answer)
            history.addLast(Turn(Turn.Role.USER, text))
            history.addLast(Turn(Turn.Role.ASSISTANT, answer))
            while (history.size > 8) history.removeFirst()

            setState(PetState.IDLE)
        } catch (e: Throwable) {
            AppLog.e(TAG, "会话异常 ${e::class.java.simpleName}: ${e.message}")
            setState(PetState.ERROR)
        }
    }

    /**
     * 流式合成并播放：首块音频一到就开始播（F-11）。
     * rawTts 为空时回退到阻塞式播放。
     */
    private suspend fun synthesizeAndPlay(
        engine: TtsEngine,
        raw: com.k2fsa.sherpa.onnx.OfflineTts?,
        sentence: String,
    ) = withContext(Dispatchers.IO) {
        setState(PetState.SPEAKING)
        try {
            if (raw != null && engine is SherpaVitsTtsEngine) {
                StreamingSynthesizer(raw).synthesize(
                    text = sentence,
                    sid = 0,
                    speed = 1.0f,
                    onFirstChunk = { chunk, sr -> beginAndFeed(chunk, sr) },
                    onChunk = { chunk, _ -> appendToTrack(chunk) },
                )
                finishTrack()
            } else {
                val pcm = engine.synthesize(sentence, null)
                player.play(pcm, sampleRateOf(engine))
                kotlinx.coroutines.delay(pcm.size * 1000L / sampleRateOf(engine))
            }
        } catch (e: Throwable) {
            AppLog.e(TAG, "TTS 失败: ${e.message}")
        }
    }

    private var currentTrack: android.media.AudioTrack? = null
    private var pendingChunks = ArrayList<ShortArray>(8)

    private fun beginAndFeed(chunk: FloatArray, sr: Int) {
        val t = player.beginStream(sr)
        currentTrack = t
        pendingChunks.clear()
        pendingChunks.add(toShort(chunk))
        flushPending(t)
    }

    private fun appendToTrack(chunk: FloatArray) {
        val t = currentTrack ?: return
        pendingChunks.add(toShort(chunk))
        flushPending(t)
    }

    private fun flushPending(t: android.media.AudioTrack) {
        if (pendingChunks.isEmpty()) return
        val pcm = pendingChunks.removeAt(0)
        if (pcm.isNotEmpty()) t.write(pcm, 0, pcm.size)
    }

    private fun finishTrack() {
        val t = currentTrack ?: return
        while (pendingChunks.isNotEmpty()) flushPending(t)
        // 等播放完，避免截断
        val written = t.bufferSizeInFrames
        var waited = 0
        while (t.playbackHeadPosition < written && waited < 20_000) {
            Thread.sleep(20); waited += 20
        }
        player.stop()
        currentTrack = null
    }

    private fun toShort(f: FloatArray): ShortArray {
        var peak = 0f
        for (v in f) { val a = kotlin.math.abs(v); if (a > peak) peak = a }
        val gain = if (peak > 0f) 0.95f / peak else 1f
        return ShortArray(f.size) {
            (f[it] * gain * 32767f).toInt().coerceIn(-32768, 32767).toShort()
        }
    }

    private fun sampleRateOf(engine: TtsEngine): Int =
        if (engine is SherpaVitsTtsEngine) SherpaVitsTtsEngine.SAMPLE_RATE
        else SherpaKokoroTtsEngine.SAMPLE_RATE

    /** 打断（barge-in） */
    fun abort() {
        llm?.abort()
        player.stop()
        currentTrack = null
        sessionJob?.cancel()
        mic.stop()
        setState(PetState.IDLE)
    }

    fun release() {
        abort()
        asr?.close(); asr = null
        tts?.close(); tts = null
        llm?.release(); llm = null
    }

    companion object {
        private const val TAG = "ConvEngine"
    }
}