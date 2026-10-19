package com.naoacrtoc.app.speech

import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineStream
import com.k2fsa.sherpa.onnx.OfflineZipformerCtcModelConfig
import com.naoacrtoc.core.speech.AsrEngine
import com.naoacrtoc.core.speech.ModelMissingException
import com.naoacrtoc.core.util.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * sherpa-onnx Zipformer-CTC 中文 ASR 实现（ADR-004 / F-06）。
 *
 * 模型目录必需文件：
 *   model.int8.onnx / tokens.txt / bbpe.model
 *
 * **禁止**回落到系统 [android.speech.SpeechRecognizer]（ADR-006 / F-02）：
 * 模型缺失时直接抛 [ModelMissingException]。
 */
class SherpaAsrEngine(
    override val engineId: String = ENGINE_ID,
    override val supportedLanguages: Set<String> = setOf("zh"),
) : AsrEngine {

    private var recognizer: OfflineRecognizer? = null
    private var stream: OfflineStream? = null

    override suspend fun load(modelDir: File) {
        withContext(Dispatchers.IO) {
            requireFiles(modelDir, "model.int8.onnx", "tokens.txt", "bbpe.model")

            val model = OfflineZipformerCtcModelConfig(
                model = File(modelDir, "model.int8.onnx").absolutePath,
            )
            // 1.13.8 的 OfflineRecognizerConfig 无 numThreads 字段；
            // assetManager 可为 null（我们从绝对路径加载模型文件，不用 assets）。
            val cfg = OfflineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
                // tokens 是 OfflineModelConfig 的顶层字段（不是 ZipformerCtc 的），
                // 缺失会在 sherpa 校验阶段报 "tokens: '' does not exist"（实测踩过）
                modelConfig = OfflineModelConfig(
                    zipformerCtc = model,
                    tokens = File(modelDir, "tokens.txt").absolutePath,
                ),
                decodingMethod = "greedy_search",
            )
            recognizer = OfflineRecognizer(null, cfg).also {
                stream = it.createStream()
            }
            AppLog.i(TAG, "ASR 就绪: ${modelDir.name}")
        }
    }

    override fun close() {
        recognizer?.release()
        recognizer = null
        stream = null
    }

    /**
     * sherpa 的 OfflineRecognizer 是**非流式**语义：
     * 一句话说完才识别。因此这里累积到 [finish] 再解码。
     * 若后续换用 Online 模型，可在此改为真流式。
     */
    override suspend fun accept(pcm: ShortArray): String {
        // 只累积，不解码。
        //
        // 关键：sherpa 的 OfflineRecognizer 是**整段语义**，zipformer 的前置卷积
        // 要求时间维至少若干帧。若按 VAD 的 20ms 帧逐次 acceptWaveform + decode，
        // 首帧只有 320 采样（特征 {1,80}），卷积输入形状不合法会直接抛
        // `Invalid input shape` —— 实测踩过。
        //
        // 因此：**整段音频在 finish() 里一次性送入**，VAD 只负责决定何时切段。
        buffer += pcm
        return ""
    }

    override suspend fun finish(): String = withContext(Dispatchers.IO) {
        val r = recognizer ?: throw ModelMissingException(engineId, "未加载")
        val s = stream ?: throw ModelMissingException(engineId, "未创建流")
        val pcm = buffer
        buffer = ShortArray(0)
        if (pcm.isEmpty()) return@withContext ""
        if (pcm.size < SAMPLE_RATE / 10) {
            // 低于 100ms 时 zipformer 的 conv 仍可能形状不合法；给出可读原因
            AppLog.w(TAG, "音频过短(${pcm.size} 采样 < 100ms)，跳过识别")
            return@withContext ""
        }

        s.acceptWaveform(shortsToFloats(pcm), SAMPLE_RATE)
        r.decode(s)
        val text = r.getResult(s).text.trim()
        // OfflineStream 无 reset()：一句话一换流
        s.release()
        stream = r.createStream()
        AppLog.i(TAG, "ASR 出字长度=${text.length}")
        text
    }

    override fun reset() {
        val r = recognizer
        if (r != null) {
            stream?.release()
            stream = r.createStream()
        }
        buffer = ShortArray(0)
    }

    private var buffer = ShortArray(0)

    private fun requireFiles(dir: File, vararg names: String) {
        names.forEach { n ->
            val f = File(dir, n)
            if (!f.exists() || f.length() == 0L) {
                throw ModelMissingException(engineId, "${dir.absolutePath}/$n 缺失")
            }
        }
    }

    companion object {
        const val ENGINE_ID = "sherpa-zipformer-ctc-zh"
        const val SAMPLE_RATE = 16_000
        private const val TAG = "SherpaAsr"

        /** ShortArray(16bit PCM) → FloatArray(-1..1)。带去直流偏置处理。 */
        fun shortsToFloats(pcm: ShortArray): FloatArray {
            val out = FloatArray(pcm.size)
            var mean = 0.0
            for (s in pcm) mean += s.toDouble()
            mean /= pcm.size

            // 输入增益归一化（实测必需）。
            //
            // 现象：TTS 合成音频能被识别，真实麦克风音频一律返回空。
            // 实测量级差异（同一台设备、同一模型）：
            //   TTS 合成   rms ≈ 2000，peak ≈ 29000（接近满幅）
            //   麦克风实录 rms ≈ 20，  peak ≈ 600（偏离满幅 ~100 倍）
            // zipformer 的 fbank 在极低能量输入下特征退化 → 出不了字。
            //
            // 处理：先去掉直流，再按峰值把信号拉到 TARGET_PEAK 附近。
            // 只在峰值**低于**目标时放大，避免把已经满幅的 TTS 音频削顶。
            var peak = 0.0
            for (x in pcm) {
                val v = (x - mean).let { if (it < 0) -it else it }.toDouble()
                if (v > peak) peak = v
            }
            val gain = when {
                peak < 1.0 -> 1.0                       // 静音，不放大噪声
                peak < TARGET_PEAK -> TARGET_PEAK / peak // 小声 → 拉上来
                else -> 1.0                              // 已够大 → 不动
            }.coerceAtMost(MAX_GAIN)

            for (i in pcm.indices) {
                out[i] = (((pcm[i] - mean) * gain) / 32768.0).toFloat()
                    .coerceIn(-1.0f, 1.0f)
            }
            return out
        }

        /** 目标峰值（相对满幅）。取 0.6 留足余量，避免增益后削顶 */
        private const val TARGET_PEAK = 0.6 * 32768.0

        /** 最大放大倍数，防止极端静音时把底噪放大成噪声海 */
        private const val MAX_GAIN = 40.0
    }
}