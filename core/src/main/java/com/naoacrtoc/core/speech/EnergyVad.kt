package com.naoacrtoc.core.speech

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * 能量阈值 VAD。
 *
 * 选型理由：先用可解释的能量法跑通链路，**不引入 Silero 等额外模型**
 * （每个额外模型都意味着分发体积与校验责任，违反 ADR-006 的最小化原则）。
 * 若实测噪声环境下误触发率不可接受，再以 ADR 替换为模型 VAD。
 *
 * 已知局限：
 *  - 稳态噪声会被误判为语音（自适应阈值部分缓解）
 *  - 扬声器串音会自触发（TTS 播放期间需降低灵敏度，见 ADR-008）
 */
class EnergyVad(
    /** 触发判定：短时能量超过自适应阈值的倍数 */
    private val triggerRatio: Float = 3.0f,
    /** 静音判定：短时能量低于阈值的比例 */
    private val silenceRatio: Float = 0.6f,
    /** 噪声基底估计的平滑系数 */
    private val baselineAlpha: Float = 0.005f,
) : VadDetector {

    private var baseline: Float = 0f
    private var initialised = false
    private var silenceRunMs: Int = 0

    override var silenceHoldMs: Int = 700

    override fun isSpeech(pcm: ShortArray): Boolean {
        if (pcm.isEmpty()) return false

        val rms = rms(pcm)
        if (!initialised) {
            baseline = rms
            initialised = true
            return false
        }

        // 只在「非语音」时更新基底，避免长语音把阈值抬上去
        val threshold = (baseline * triggerRatio).coerceIn(MIN_FLOOR, MAX_THRESHOLD)
        val speech = rms > threshold

        if (!speech) {
            baseline += (rms - baseline) * baselineAlpha
            silenceRunMs += 10
        } else {
            silenceRunMs = 0
        }

        lastSpeech = speech
        return speech
    }

    override fun reset() {
        baseline = 0f
        initialised = false
        silenceRunMs = 0
        lastSpeech = false
    }

    /** 静音已持续是否超过 hold 阈值（供管道判定「一句话结束」） */
    fun isSilenceSustained(): Boolean = silenceRunMs >= silenceHoldMs

    private var lastSpeech: Boolean = false
    val isSpeechActive: Boolean get() = lastSpeech

    private fun rms(pcm: ShortArray): Float {
        var acc = 0.0
        for (s in pcm) acc += s.toDouble() * s.toDouble()
        return sqrt(acc / pcm.size).toFloat()
    }

    companion object {
        /**
         * 绝对下限，防止全静音环境下阈值趋近 0 而任何噪声都触发。
         *
         * 实测修正：一加5T 上 VOICE_RECOGNITION 采到的人声 RMS 只有 **~25**
         * （avg 3.1），原值 300 比真实语音高一个数量级 —— VAD **永远不可能触发**，
         * 表现为「点击宠物 → 录 15 秒 → 未采集到有效语音」。
         *
         * 改为 12：既高于环境底噪（实测 avg 3.1），又远低于真实语音（~25），
         * 留出约 2 倍余量。真正起作用的仍是自适应基底 × triggerRatio。
         */
        private const val MIN_FLOOR = 12f

        /** 触发倍数的兜底上界，避免强噪声把基底拉得过高导致灵敏度崩塌 */
        private const val MAX_THRESHOLD = 900f
    }
}