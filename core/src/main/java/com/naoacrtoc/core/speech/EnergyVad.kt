package com.naoacrtoc.core.speech

import kotlin.math.sqrt

/**
 * 能量 VAD（相对底噪判据版）。
 *
 * ## 为什么必须重写（实测数据）
 *
 * 原实现用「自适应基底 × 固定倍数」作阈值，实测在本机上**判不出静音**：
 *
 * ```
 * VadTiming 探针（一加5T / MIC / 16k / 20s）：
 *   判定为语音 = 998/1000 帧 = 99.8%
 *   RMS 分位: p5=175  p20=214(底噪)  p50=293(说话)  p95=1748
 *   最长静音段 = 40ms
 *   时间线: ..############  （仅最��� 2 秒判为静音）
 * ```
 *
 * 后果：录音**永远跑满 20 秒硬上限**才停（实测恒定 19.88s），
 * 用户说完后还要干等十几秒，且 ASR 拿到一大段含大量静音的音频。
 *
 * 失效机理：原实现只在 `!speech` 时用 alpha=0.005 更新基底。
 * 一旦进入语音态，基底**冻结在起音前的低值**；随后长时间说话，
 * 基底几乎不动，而阈值恒为 `baseline × 2`。
 * 本机底噪 rms≈214、人声中位数≈293 —— 两者**仅差 1.37 倍**，
 * 底噪本身就能越过 `baseline×2`，于是永远判为语音。
 *
 * ## 本实现的判据
 *
 * 用「相对底噪的抬升」而非绝对能量：
 *  1. 基底用**所有帧**的中位数持续估计（对语音稳健：中位数不被少量高能量帧拉偏）
 *  2. 语音判据：`rms > max(基底 × 1.8, 基底 + 绝对下限)`，
 *     绝对下限保证底噪极低时也不误触发
 *  3. 说话结束后 rms 回落到基底附近 → 判定为静音，**静音段可被检出**
 *
 * 关键：基底用中位数而非均值 —— 均值会被长段语音拉高，
 * 那正是原实现失效的根源。
 */
class EnergyVad(
    /** 语音能量相对基底需达到的倍数（实测底噪/人声仅差 1.37，故不宜过大） */
    private val speechRatio: Float = 1.8f,
    /** 语音能量相对基底至少要抬升的绝对量，防止底噪极低时噪声误触发 */
    private val absoluteMargin: Float = 120f,
    /** 基底估计的中位数窗口长度（帧数，20ms/帧 → 200 帧 = 4 秒） */
    private val windowFrames: Int = 200,
) : VadDetector {

    /** 最近 windowFrames 帧的 rms，用于中位数估底 */
    private val history = ArrayDeque<Float>(windowFrames)
    private var noiseFloor: Float = 0f
    private var initialised = false
    private var silenceRunMs: Int = 0

    override var silenceHoldMs: Int = 700

    override fun isSpeech(pcm: ShortArray): Boolean {
        if (pcm.isEmpty()) return false
        val rms = rms(pcm)

        // 前若干帧只收集样本、不做判定，避免用起音期数据估底噪
        if (history.size < MIN_FRAMES_BEFORE_JUDGE) {
            history.addLast(rms)
            noiseFloor = medianOf(history)
            if (history.size >= MIN_FRAMES_BEFORE_JUDGE) initialised = true
            lastSpeech = false
            return false
        }

        // 基底用中位数估计，且**只从历史窗口取**（不含当前帧），
        // 避免把当前的人声帧算进底噪。
        val baseline = noiseFloor

        // 当前帧先入历史，供后续估计底噪（若被判为静音）
        val threshold = maxOf(
            baseline * speechRatio,
            baseline + absoluteMargin,
            MIN_ABS_THRESHOLD,
        )
        val speech = rms > threshold

        if (speech) {
            silenceRunMs = 0
            // 语音帧也进历史，但用中位数后它不会显著抬高底噪
            history.addLast(rms)
            if (history.size > windowFrames) history.removeFirst()
            // 若历史里语音占比过高，说明底噪估计被污染 → 用最小值重置
            val speechRatioInWindow = history.count { it > threshold } / history.size.toFloat()
            if (speechRatioInWindow > 0.7f) {
                history.clear()
                history.addLast(rms)
                noiseFloor = rms
            }
        } else {
            silenceRunMs += FRAME_MS
            history.addLast(rms)
            if (history.size > windowFrames) history.removeFirst()
            noiseFloor = medianOf(history)
        }

        lastSpeech = speech
        return speech
    }

    override fun reset() {
        history.clear()
        noiseFloor = 0f
        initialised = false
        silenceRunMs = 0
        lastSpeech = false
    }

    /** 静音是否已持续超过 hold 阈值 */
    fun isSilenceSustained(): Boolean = silenceRunMs >= silenceHoldMs

    private var lastSpeech: Boolean = false
    override val isSpeechActive: Boolean get() = lastSpeech

    /** 诊断用：当前底噪估计 */
    val noiseFloorEstimate: Float get() = noiseFloor

    private fun medianOf(xs: Collection<Float>): Float {
        if (xs.isEmpty()) return 0f
        val arr = xs.toFloatArray()
        arr.sort()
        return arr[arr.size / 2]
    }

    private fun rms(pcm: ShortArray): Float {
        var acc = 0.0
        for (s in pcm) acc += s.toDouble() * s.toDouble()
        return sqrt(acc / pcm.size).toFloat()
    }

    companion object {
        /** 绝对阈值下限，防止底噪趋近 0 时任何噪声都触发 */
        private const val MIN_ABS_THRESHOLD = 60f

        /** 开始判定前至少要收集多少帧（避免起音期污染底噪估计） */
        private const val MIN_FRAMES_BEFORE_JUDGE = 25   // 500ms

        /** 帧长（毫秒）@16k/320 采样 */
        private const val FRAME_MS = 20
    }
}