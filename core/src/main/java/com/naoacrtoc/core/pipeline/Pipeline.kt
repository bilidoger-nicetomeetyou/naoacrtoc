package com.naoacrtoc.core.pipeline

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

    /**
     * r7（D-QTTS-r7）：带**输出语言提示**的构造重载。
     *
     * `lang` 取 `"zh"` / `"en"` 时在 user turn 头部注入语言标记
     * （M2 定稿：`（中文）` / `(EN)`）；其它值不注入。
     * 默认实现回退旧签名 —— 未实现该重载的 [PromptBuilder] 调用方零影响。
     */
    fun build(userText: String, history: List<Turn>, lang: String): String =
        build(userText, history)
}