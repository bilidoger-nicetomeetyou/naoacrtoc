package com.naoacrtoc.core.speech

/**
 * 语音识别引擎抽象（ADR-004 冻结条款：禁止业务层直接触碰 sherpa-onnx）。
 *
 * 契约：
 *  - 实现必须支持**流式**输入（[accept]），以便边说边识别
 *  - [finish] 时产出最终文本
 *  - 任何实现都**不得**回落到系统 [android.speech.SpeechRecognizer]（ADR-006 / F-02）
 */
interface AsrEngine {

    /** 引擎标识，用于模型仓匹配 */
    val engineId: String

    /** 该引擎覆盖的语种集合（BCP-47） */
    val supportedLanguages: Set<String>

    /** 加载模型。模型缺失必须抛 [ModelMissingException]，禁止静默降级。 */
    suspend fun load(modelDir: java.io.File)

    /** 释放资源。可重复调用。 */
    fun close()

    /** 输入一段 PCM（16kHz 单声道 16bit）。返回增量识别文本，可为空串。 */
    suspend fun accept(pcm: ShortArray): String

    /** 结束本轮识别，返回最终文本 */
    suspend fun finish(): String

    /** 中止本轮识别并复位 */
    fun reset()

    companion object {
        const val SAMPLE_RATE = 16_000
    }
}

/**
 * 语音合成引擎抽象（ADR-004 冻结条款）。
 *
 * 契约：
 *  - [synthesize] 必须按**输出文本的实际语种**选择音色（ADR-007 / F-08）
 *  - 禁止回落到系统 [android.speech.tts.TextToSpeech]（ADR-006 / F-02）
 *
 * 能力声明（D-ROUTE-01 路由表契约）：[supportedLanguages] 与 [nativeSampleRate] 是
 * 引擎对路由器**如实承诺**的能力面——路由按它做能力比对与播放重采样决策，
 * 缺声明 = 不可路由（可靠更换的前提）。声明超出真实能力 = 缺陷（例：VITS 声明 en）。
 */
interface TtsEngine {

    val engineId: String

    /** 该引擎**实际可朗读**的语种集合（BCP-47 基本码）。路由能力比对依据。 */
    val supportedLanguages: Set<String>

    /** 引擎原生输出采样率（Hz）。播放链据此重采样，不依赖实测猜值。 */
    val nativeSampleRate: Int

    /** 该引擎支持的音色，key 为音色 ID，value 为可读名 */
    val voices: Map<String, String>

    suspend fun load(modelDir: java.io.File)

    fun close()

    /**
     * 合成一段文本。
     * @param text 待合成文本（调用方需保证是适合朗读的片段，不含 markdown）
     * @param voiceId 音色 ID，null 表示由引擎按语种自动选择
     * @return 引擎**原生采样率**的单声道 16bit PCM（实现各自声明：VITS≈8kHz / Kokoro 24kHz）；
     *         消费方负责按播放链重采样——ConvEngine：VITS 8k→16k 后播放，Kokoro 24k 直通
     */
    suspend fun synthesize(text: String, voiceId: String? = null): ShortArray
}

/**
 * 语音活动检测。用于切分用户说话起止。
 */
interface VadDetector {

    /** 送入一帧 PCM，返回该帧是否包含语音 */
    fun isSpeech(pcm: ShortArray): Boolean

    /** 当前是否处于语音态（监视协程轮询用；实现需与 isSpeech 状态一致） */
    val isSpeechActive: Boolean

    /** 重置内部状态 */
    fun reset()

    /** 自适应参数：静音多少毫秒后判定一句话结束 */
    var silenceHoldMs: Int
}

/** 模型缺失。**禁止**用系统引擎兜底（ADR-006 冻结条款 F-02）。 */
class ModelMissingException(
    val engineId: String,
    val expectedDir: String,
) : IllegalStateException(
    "模型缺失: engine=$engineId, 期望目录=$expectedDir。" +
        "根据 ADR-006（F-02），禁止回落到系统 TTS/ASR，请在应用内下载对应模型。"
)