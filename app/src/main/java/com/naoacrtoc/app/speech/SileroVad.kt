package com.naoacrtoc.app.speech

import android.content.res.AssetManager
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.VadModelConfig
import com.naoacrtoc.core.speech.VadDetector
import com.naoacrtoc.core.util.AppLog

/**
 * Silero VAD 适配器（sherpa-onnx 官方分段器模式）。
 *
 * ## 为什么替换 EnergyVad（R-16，实测 VadProbe/vadab 三轮取证）
 *
 * 能量 VAD 的判据是「能量相对基底抬升」，**物理上无法区分人声与环境声**：
 * 用户环境另一台设备持续播放有声故事（人类语音），能量与人声同级
 * （实测 RMS：底噪 p20≈214，人声 p50≈293，仅差 1.37 倍），导致
 * 故事音被判为用户语音 → ASR 收到混合/孤立故事音 → `<unk>`/退化回答，
 * 且说完后永远等不到静音段（录音恒跑 20s 硬上限）。
 *
 * Silero 是神经声学判别。同一全真环境三轮实测的关键分离度：
 *
 * | 相位                     | 概率 p50 | 概率 p95 |
 * |--------------------------|---------|---------|
 * | 远场故事音（另一设备）   | 0.17–0.39 | 0.64–0.92 |
 * | 近场目标语音（受控 TTS） | 0.92–0.96 | 0.97–0.98 |
 *
 * 近场语音**持续**维持在 0.9+，而故事音多数时间 <0.5（叙述句間歇）。
 *
 * ## 生产模式：官方分段器 + threshold=0.75
 *
 * 不用 `compute()` 自制滞回：sherpa 分段器自带 min_speech_duration /
 * min_silence_duration 门控，语义与 push-to-talk 的「说完判定」完全吻合
 * （实测探针确认 `isSpeechDetected` 在起音门控通过后置位、静音回落延后）。
 * 阈值取 0.75 的依据（实测）：
 *   - 近场语音窗口 75–100% 概率超过 0.55、持续越过 0.75（p50≈0.95）→ 不漏；
 *   - 故事音偶发尖峰 p95 最高 0.92，但需**持续 300ms**越过 0.75 才置位
 *     → 探针三轮中两轮故事音全灭，一轮（连续大声叙述）漏进一个 0.73s 短段。
 *
 * ## 段队列管理（内存安全）
 *
 * 分段器会在段结束时缓存整段音频；我们只消费 `isSpeechDetected` 状态
 * （ASR 用的是另一条采集缓冲），因此必须立即 `pop()` 把段内容丢掉，
 * 否则长对话会累积 FloatArray 无限增长（OOM 风险）。
 *
 * 与 EnergyVad 对外完全同构：实现 [VadDetector] 并暴露同名 [isSpeechActive]，
 * 调用方（会话监视协程）零改动；模型加载失败时 `functional=false`，
 * 由调用方退化 EnergyVad（老行为兜底，**禁止**用静默吞方式掩盖）。
 */
class SileroVad(
    assets: AssetManager,
    modelPath: String = DEFAULT_MODEL_PATH,
) : VadDetector {

    private val sv: com.k2fsa.sherpa.onnx.Vad =
        com.k2fsa.sherpa.onnx.Vad(
            assets,
            VadModelConfig(
                sileroVadModelConfig = SileroVadModelConfig(
                    model = modelPath,
                    threshold = THRESHOLD,
                    minSpeechDuration = MIN_SPEECH_S,
                    minSilenceDuration = MIN_SILENCE_S,
                    windowSize = SILERO_WINDOW,
                ),
                sampleRate = 16_000,
                numThreads = 1,
            ),
        )

    private val window = FloatArray(SILERO_WINDOW)
    private var windowFill = 0

    override var silenceHoldMs: Int = 700

    /** 模型是否已生效（加载/运行异常时 false，调用方退化 EnergyVad） */
    var functional: Boolean = true
        private set

    override fun isSpeech(pcm: ShortArray): Boolean {
        if (!functional) return false
        return try {
            for (s in pcm) {
                window[windowFill++] = s / 32768f
                if (windowFill == SILERO_WINDOW) {
                    windowFill = 0
                    // DEF-13c 概率侦察（2026-10-27 用户实报「我说的一句话,聊天记录没有」）：
                    // NS/AEC 挂链后 VAD 依旧 0 帧——用户真声概率落灰区（预计 0.5-0.75）
                    // 被 threshold 0.75 卡死。每 16 窗打 p50/p95/max 一次摸值低频打点，
                    // 据实拍板阈值（固定增益刀先被 VadGainProbe 否决——非单调不可用）。
                    val prob = sv.compute(window.copyOf())
                    probAccum.add(prob)
                    if (probAccum.size >= 16) {
                        val sorted = probAccum.sorted()
                        AppLog.i(
                            "SileroVad",
                            "概率: p50=${"%.2f".format(sorted[sorted.size / 2])} " +
                                "p95=${"%.2f".format(sorted[(sorted.size * 95 / 100).coerceAtMost(sorted.size - 1)])} " +
                                "max=${"%.2f".format(sorted.last())}",
                        )
                        probAccum.clear()
                    }
                    sv.acceptWaveform(window.copyOf())
                    // 立即丢弃已完成的段，防内存累积（见类注释）
                    if (!sv.empty()) {
                        sv.front()
                        sv.pop()
                    }
                }
            }
            sv.isSpeechDetected()
        } catch (e: Throwable) {
            functional = false
            AppLog.e(TAG, "SileroVad 判别异常，需退化 EnergyVad: ${e.message}")
            false
        }
    }

    private val probAccum = ArrayList<Float>(32)

    override fun reset() {
        windowFill = 0
        runCatching {
            sv.clear()      // 丢弃未产出段
            sv.reset()      // 复位模型内部状态
        }
    }

    /** 当前是否处于语音态（监视协程 20ms 轮询用，与 EnergyVad 同名同义） */
    override val isSpeechActive: Boolean get() = if (functional) sv.isSpeechDetected() else false

    fun release() {
        runCatching { sv.release() }
    }

    companion object {
        private const val TAG = "SileroVad"

        /** Silero 16kHz 固定分析窗（512 样本 = 32ms） */
        const val SILERO_WINDOW = 512

        /**
         * 置信阈值。历史基准（VadProbe/vadab）：近场语音 p50≈0.95；远场故事音
         * p50≈0.18–0.39 / p95 0.64–0.92，0.75 保证「大声持续叙述」以外排除。
         *
         * DEF-13c 修订（2026-10-27 概率侦察打点实测）：**用户真实语音的概率落
         * 0.55-0.68 灰区**（说话样本 max=0.55/0.68——静音窗 p50 仅 0.02-0.06，
         * 分离度健康）→ 0.75 恒 0 帧 → 真全拦（DEF-13 静默拦截刀连坐真话）。
         * 0.55 切入灰区放行真声；配 MIN_SPEECH_S 300ms + NS（已挂链）+ DEF-13
         * 短单字澄清门 + DEF-13b 机自声 LCS 门——漏峰的代价面被下游多层兜住。
         */
        const val THRESHOLD = 0.55f

        /** 最短成音时长：过滤故事音短尖峰（实测故事偶发单句 0.6–0.9s，仍可能漏） */
        const val MIN_SPEECH_S = 0.3f

        /** 段内静音多久关闭当前段（同时是 isSpeechDetected 回落的延迟） */
        const val MIN_SILENCE_S = 0.5f

        const val DEFAULT_MODEL_PATH = "vad/silero_vad.onnx"
    }
}
