package com.naoacrtoc.core.pipeline

import com.naoacrtoc.core.speech.AsrEngine
import com.naoacrtoc.core.speech.ModelMissingException
import com.naoacrtoc.core.speech.TtsEngine
import com.naoacrtoc.core.speech.VadDetector
import com.naoacrtoc.core.util.AppLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch

/**
 * 语音管道编排（`03-speech-pipeline.md`）。
 *
 * 状态机持有者。`app.pet` 只订阅 [events] 渲染，不持有业务状态（F-01）。
 *
 * 线程契约（ADR-002 / F-04）：
 *  - 本类运行在**管道作用域**，不是主线程
 *  - 音频、TTS 的阻塞调用各自在依赖内部线程执行
 *  - LLM 的阻塞调用由 [LlmPort] 实现负责线程归属
 */
class VoicePipeline(
    private val scope: CoroutineScope,
    private val asr: AsrEngine,
    private val tts: TtsEngine,
    private val vad: VadDetector,
    private val llm: LlmPort,
    private val promptBuilder: PromptBuilder,
    private val config: PipelineConfig = PipelineConfig(),
) {
    private val _events = MutableSharedFlow<PipelineEvent>(extraBufferCapacity = 64)
    val events: SharedFlow<PipelineEvent> = _events

    private var state: PetState = PetState.IDLE
    private val history = ArrayDeque<Turn>()
    private var turnJob: Job? = null

    /** TTS 队列：播放期间的句子在此排队 */
    private val ttsQueue = Channel<String>(capacity = 3)

    /** 协作式中止标志（ADR-008） */
    @Volatile
    private var aborted = false

    fun currentState(): PetState = state

    // ---------------------------------------------------------------- 状态迁移

    private suspend fun transition(next: PetState) {
        if (state == next) return
        val from = state
        state = next
        AppLog.i(TAG, "状态迁移 $from → $next")
        _events.emit(PipelineEvent.StateChanged(from, next))
    }

    // ---------------------------------------------------------------- 对外入口

    /** 用户按下开始说话 */
    fun startListening() {
        turnJob?.cancel()
        turnJob = scope.launch {
            try {
                transition(PetState.LISTENING)
                asr.reset()

                // 流式送入音频直到一句话结束
                val text = runStreamingRecognise()
                if (aborted) return@launch
                if (text.isBlank()) {
                    transition(PetState.IDLE)
                    return@launch
                }
                _events.emit(PipelineEvent.Utterance(text))

                transition(PetState.THINKING)
                val prompt = promptBuilder.build(text, history.toList())
                val answer = llm.chat(text, history.toList(), prompt).collect { token ->
                    _events.emit(PipelineEvent.Token(token))
                    if (aborted) return@collect
                    // 句级切分 → 立即排队 TTS，与后续生成并行
                    splitter.push(token)?.let { queueSentence(it) }
                }

                splitter.finish()?.let { queueSentence(it) }
                history.addLast(Turn(Turn.Role.USER, text))
                history.addLast(Turn(Turn.Role.ASSISTANT, answer))
                while (history.size > MAX_HISTORY) history.removeFirst()
            } catch (e: ModelMissingException) {
                AppLog.e(TAG, "模型缺失", e)
                _events.emit(PipelineEvent.Failure(PipelineEvent.Stage.MODEL, e.message ?: "模型缺失"))
                transition(PetState.ERROR)
            } catch (e: Exception) {
                AppLog.e(TAG, "管道异常", e)
                _events.emit(PipelineEvent.Failure(PipelineEvent.Stage.LLM, e.message ?: e::class.java.simpleName))
                transition(PetState.ERROR)
            }
        }
    }

    /** 播放泵：把队列里的句子合成并发出音频 */
    fun startPlayback() {
        scope.launch {
            try {
                for (sentence in ttsQueue) {
                    if (aborted) continue
                    transition(PetState.SPEAKING)
                    val pcm = tts.synthesize(sentence)
                    if (pcm.isNotEmpty()) {
                        _events.emit(PipelineEvent.Speech(pcm, tts.estimateDurationMs(sentence)))
                    }
                }
                if (config.autoListenAfterSpeak) transition(PetState.LISTENING)
                else transition(PetState.IDLE)
            } catch (e: Exception) {
                AppLog.e(TAG, "TTS 失败", e)
                _events.emit(PipelineEvent.Failure(PipelineEvent.Stage.TTS, e.message ?: "TTS 失败"))
            }
        }
    }

    /**
     * 打断（barge-in）。协作式：置标志，由生成循环在下一个 token 检查点退出。
     */
    fun abort() {
        if (!aborted) AppLog.i(TAG, "收到中止请求")
        aborted = true
        splitter.reset()
        asr.reset()
        vad.reset()
        ttsQueue.trySend("")   // 唤醒播放泵
    }

    // ---------------------------------------------------------------- 内部

    private val splitter = SentenceSplitter()

    private suspend fun runStreamingRecognise(): String {
        // 音频源由 app 层注入 AudioTrack/AudioRecord；这里消费 asr 的流式结果。
        // 具体采集循环见 PROJECT-003 的 AudioCapturePort。
        while (true) {
            val partial = asr.finish()
            if (partial.isNotBlank()) return partial
            if (vad.isSpeech(pcm = EMPTY)) break
        }
        return ""
    }

    private fun queueSentence(sentence: String) {
        if (sentence.isBlank()) return
        val result = ttsQueue.trySend(sentence)
        if (result.isFailure) {
            AppLog.w(TAG, "TTS 队列已满，丢弃最早句子")
        }
    }

    companion object {
        private const val TAG = "VoicePipeline"
        private const val MAX_HISTORY = 12
        private val EMPTY = ShortArray(0)
    }
}