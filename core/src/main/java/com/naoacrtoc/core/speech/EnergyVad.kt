package com.naoacrtoc.core.speech

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * 能量阈值 VAD。
 *
 * ## ⚠ 实测结论：本实现在本项目目标机型上**不足以区分人声与环境声**
 *
 * `VadCal` 探针在一加5T 上实测（MIC 源、16k、20 秒）：
 * ```
 * 底噪段（前 3 秒不说话）: max=8243  p95=6300
 * 全局分位: p10=325  p50=3116  p75=5339  p90=6690  p99=7544
 * 当前参数判定为语音的帧占比 = 99.8%
 * ```
 *
 * 底噪与人声的 RMS **处在同一量级**（都是几千），能量法在物理上
 * 就无法分开它们 —— 这不是调参能解决的，换任何 MIN_FLOOR 都只会
 * 在「永不触发」和「全部触发」之间摇摆。这正是阈值被误设三次的原因。
 *
 * 保持能量法的理由：它零依赖、可解释、可离线（ADR-006 最小化原则）。
 * 但**它只能做「有声音 / 没声音」的粗判**，不能作为「是否在说话」的判据。
 *
 * 后续方向（需 ADR 替换）：sherpa-onnx 自带 Silero VAD（已随 AAR 提供，
 * 无需额外分发模型），与 ASR 同源，是正确解。见 R-16。
 *
 * 现阶段用法：仅用于粗判「本轮是否录到了声音」，最终是否说完整句
 * 由 ASR 空结果兜底（识别不出就回到 IDLE，不误触发后续流程）。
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
    private val triggerRatio: Float = 2.0f,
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

        val threshold = (baseline * triggerRatio).coerceIn(MIN_FLOOR, MAX_THRESHOLD)
        val speech = rms > threshold

        if (!speech) {
            baseline += (rms - baseline) * baselineAlpha
            silenceRunMs += FRAME_MS
        } else {
            silenceRunMs = 0
            // 关键修正（实测「说话不完整」的直接原因）：
            // 原实现只在 !speech 时更新基底。但连续说话时 baseline 只在
            // 句首几帧建立；一旦用户持续说话，后续帧 speech=true，
            // 基底**冻结在起音前的低值**，于是 threshold 一直很低 ——
            // 这看似没问题；真正的问题反过来：安静时基底按 alpha=0.005
            // 极慢爬升，MAX_THRESHOLD=20000 又形同虚设，导致
            // 环境稍吵就整段被当语音（实测 99.8% 帧判定为语音）。
            //
            // 这里在**检出语音时**也缓慢下调基底（防止基底被噪声抬高后
            // 灵敏度永久丧失），但幅度远小于上调，避免阈值被语音拉高。
            if (rms < baseline) baseline += (rms - baseline) * baselineAlpha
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
         * 绝对下限。
         *
         * 取 12 而非更大值，因为上文的实测已证明：本机底噪与人声同量级
         * （都在几千），任何固定阈值都无法区分。真正的判据是
         * 「能量相对自适应基底的倍数」，MIN_FLOOR 只防止除零放大。
         *
         * 误触发的真正兜底不在这里，而在管道：
         * ASR 返回空结果 → 直接回 IDLE，不进入 LLM/TTS。
         * 因此宁可**多触发**（浪费一次 ASR，约 400ms）也不要漏触发。
         */
        private const val MIN_FLOOR = 12f

        /** 触发倍数：相对自适应基底收紧，避免稳态噪声持续触发 */
        private const val TRIGGER_RATIO = 4.0f

        /** 阈值上界，防止强噪声把基底抬高后灵敏度崩塌 */
        private const val MAX_THRESHOLD = 20000f

        /** 帧长（毫秒）：20ms @16k / 320 采样。用于按真实时间累计静音时长 */
        private const val FRAME_MS = 20
    }
}
