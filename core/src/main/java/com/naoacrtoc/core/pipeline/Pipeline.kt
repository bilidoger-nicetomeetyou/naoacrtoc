package com.naoacrtoc.core.pipeline

import com.naoacrtoc.core.speech.AsrEngine
import com.naoacrtoc.core.speech.TtsEngine

/**
 * 宠物状态机（ADR-001 冻结条款 F-01）。
 *
 * **本枚举是悬浮窗唯一需要知道的东西**——悬浮窗只渲染状态，不持有业务逻辑。
 */
enum class PetState {
    /** 空闲待机，可被唤醒 */
    IDLE,

    /** 正在录音，VAD 检测到用户语音 */
    LISTENING,

    /** ASR 完成，等待/正在推理 */
    THINKING,

    /** 正在合成并播放语音 */
    SPEAKING,

    /** 出错，等待用户处理 */
    ERROR,

    /**
     * 正在加载引擎（解压模型 + 加载 ASR/LLM/TTS + 预热）。
     *
     * 首启需要解压约 730MB 模型并加载三个引擎，实测耗时约 25 秒。
     * 该状态在**服务启动时**就进入，用户不必等到点击才发现要等。
     */
    LOADING,
}

/**
 * 语音管道的事件流。UI 与悬浮窗都只消费这个。
 */
sealed interface PipelineEvent {
    /** 状态迁移 */
    data class StateChanged(val from: PetState, val to: PetState) : PipelineEvent

    /** VAD 切分出的一句话结束 */
    data class Utterance(val text: String) : PipelineEvent

    /** LLM 增量 token */
    data class Token(val text: String) : PipelineEvent

    /** LLM 一句完成（已按句切分，可送 TTS） */
    data class Sentence(val text: String) : PipelineEvent

    /** TTS 音频就绪（含时长，供口型动画调度） */
    data class Speech(val pcm: ShortArray, val durationMs: Int) : PipelineEvent {
        override fun equals(other: Any?): Boolean =
            other is Speech && durationMs == other.durationMs

        override fun hashCode(): Int = durationMs
    }

    /** 错误 */
    data class Failure(val stage: Stage, val message: String) : PipelineEvent

    enum class Stage { AUDIO, ASR, LLM, TTS, MODEL }
}

/**
 * 语音管道配置。
 */
data class PipelineConfig(
    val vadSilenceHoldMs: Int = 700,
    val maxLlmTokens: Int = 256,
    val temperature: Float = 0.7f,
    val autoListenAfterSpeak: Boolean = true,
)

/**
 * 管道需要的依赖。由 app 层注入，core 不持有具体实现。
 */
data class PipelineDeps(
    val asr: AsrEngine,
    val tts: TtsEngine,
    val promptBuilder: PromptBuilder,
    val llm: LlmPort,
)

/**
 * LLM 端口。core 不依赖 llamacpp 模块（保持依赖方向，见 01-framework-boundary）。
 *
 * `prompt` 由调用方用 [PromptBuilder] 构造后传入：
 * core 负责"什么时候问"，人格由 [PromptBuilder] 负责"怎么问"，职责分离。
 */
interface LlmPort {
    suspend fun chat(
        userText: String,
        history: List<Turn>,
        prompt: String,
    ): AsyncText
}

/** 对话轮次 */
data class Turn(val role: Role, val text: String) {
    enum class Role { USER, ASSISTANT }
}

/**
 * 增量文本输出。
 * 回调允许挂起：管道需要在 token 回调里 emit 事件并可能做其他挂起操作。
 */
fun interface AsyncText {
    suspend fun collect(
        onToken: suspend (String) -> Unit,
    ): String
}

/**
 * 构造发给 LLM 的完整 prompt。
 * 抽成接口是为了让"宠物人格"可替换而不触碰管道。
 */
interface PromptBuilder {
    fun build(userText: String, history: List<Turn>): String
}