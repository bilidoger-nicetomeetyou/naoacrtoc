package com.naoacrtoc.app.speech

import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineStream
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import com.k2fsa.sherpa.onnx.OfflineZipformerCtcModelConfig
import com.naoacrtoc.core.speech.AsrEngine
import com.naoacrtoc.core.speech.ModelMissingException
import com.naoacrtoc.core.util.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * sherpa-onnx 离线 ASR 实现（ADR-004 / F-06），**按目录形制自适应**：
 *
 * 形制 A —— zipformer-**CTC** 中文单档（zipformer-ctc-zh-int8-2025-07-03）：
 *   model.int8.onnx / tokens.txt / bbpe.model
 * 形制 B —— zipformer-**transducer** 中英双语（zipformer-zh-en-2023-11-22）：
 *   encoder.int8.onnx / decoder.onnx / joiner.int8.onnx / tokens.txt
 *   （bbpe.model 仅训练期用，不参与运行时）
 *
 * 两者同属 OfflineRecognizer 非流式整段语义，accept/finish 行为完全一致。
 *
 * **禁止**回落到系统 [android.speech.SpeechRecognizer]（ADR-006 / F-02）：
 * 模型缺失时直接抛 [ModelMissingException]。
 */
class SherpaAsrEngine(
    override var engineId: String = ENGINE_ID,
    override var supportedLanguages: Set<String> = setOf("zh"),
) : AsrEngine {

    private var recognizer: OfflineRecognizer? = null
    private var stream: OfflineStream? = null

    override suspend fun load(modelDir: File) {
        withContext(Dispatchers.IO) {
            val encoder = File(modelDir, "encoder.int8.onnx")
            val modCfg: OfflineModelConfig = if (encoder.isFile && encoder.length() > 0L) {
                // 形制 B：中英双语 transducer。int8 encoder/joiner + fp32 decoder（文档推荐组合）
                requireFiles(
                    modelDir,
                    "encoder.int8.onnx", "decoder.onnx", "joiner.int8.onnx", "tokens.txt",
                )
                engineId = ENGINE_ID_MULTI
                supportedLanguages = setOf("zh", "en")
                OfflineModelConfig(
                    transducer = OfflineTransducerModelConfig(
                        encoder = encoder.absolutePath,
                        decoder = File(modelDir, "decoder.onnx").absolutePath,
                        joiner = File(modelDir, "joiner.int8.onnx").absolutePath,
                    ),
                    tokens = File(modelDir, "tokens.txt").absolutePath,
                )
            } else {
                // 形制 A：中文 CTC 单文件。
                requireFiles(modelDir, "model.int8.onnx", "tokens.txt", "bbpe.model")
                engineId = ENGINE_ID
                supportedLanguages = setOf("zh")
                OfflineModelConfig(
                    // tokens 是 OfflineModelConfig 的顶层字段（不是 ZipformerCtc 的），
                    // 缺失会在 sherpa 校验阶段报 "tokens: '' does not exist"（实测踩过）
                    zipformerCtc = OfflineZipformerCtcModelConfig(
                        model = File(modelDir, "model.int8.onnx").absolutePath,
                    ),
                    tokens = File(modelDir, "tokens.txt").absolutePath,
                )
            }
            // 1.13.8 的 OfflineRecognizerConfig 无 numThreads 字段；
            // assetManager 可为 null（我们从绝对路径加载模型文件，不用 assets）。
            val cfg = OfflineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
                modelConfig = modCfg,
                decodingMethod = "greedy_search",
            )
            recognizer = OfflineRecognizer(null, cfg).also {
                stream = it.createStream()
            }
            AppLog.i(TAG, "ASR 就绪: ${modelDir.name} id=$engineId langs=$supportedLanguages")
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
        const val ENGINE_ID_MULTI = "sherpa-zipformer-zh-en-trans"
        const val SAMPLE_RATE = 16_000
        private const val TAG = "SherpaAsr"

        /** ShortArray(16bit PCM) → FloatArray(-1..1)。带去直流偏置处理。 */
        fun shortsToFloats(pcm: ShortArray): FloatArray {
            val out = FloatArray(pcm.size)
            var mean = 0.0
            for (s in pcm) mean += s.toDouble()
            mean /= pcm.size

            // 输入增益归一化 —— 这是「真人说话识别不出」的直接原因。
            //
            // AcousticLoopback 回环测试给出决定性对比（同一台设备、同一模型）：
            //   回环（扬声器→麦克风）: peak=18292 rms=3060 → 逐字识别成功
            //   真人轻声实录:peak=153  rms=9.8   → 识别为空
            // 差距 120 倍以上。zipformer 的 fbank 在这种低能量输入下特征退化。
            //
            // 原实现用固定上限 MAX_GAIN=40，实测需要 128~193 倍 —— 不够，
            // 所以轻声说话始终识别不出来。
            //
            // 现在改为**按底噪自适应**：
            //   取信号的低分位当底噪（避开人声本身），要求人声段至少高出
            //   底噪 MIN_SNR_DB，并用分位数估计的「人声能量」决定增益，
            //   而不是只看峰值 —— 峰值会被偶发爆音带偏，导致增益算得过小。
            val (gain, why) = computeGain(pcm, mean)
            if (gain != 1.0) {
                AppLog.i(TAG, "输入增益 ${"%.1f".format(gain)}× ($why) peak=${peakOf(pcm)}")
            }

            for (i in pcm.indices) {
                out[i] = (((pcm[i] - mean) * gain) / 32768.0).toFloat()
                    .coerceIn(-1.0f, 1.0f)
            }
            return out
        }

        /** 目标峰值（相对满幅）。取 0.6 留足余量，避免增益后削顶 */
        private const val TARGET_PEAK = 0.6 * 32768.0

        /** 最大放大倍数：防止极端静音时把底噪放大成噪声海 */
        private const val MAX_GAIN = 400.0

        /** 要求人声段至少高出底噪的倍数（按能量平方比） */
        private const val MIN_SNR = 12.0

        private fun peakOf(p: ShortArray): Int {
            var m = 0
            for (v in p) { val a = kotlin.math.abs(v.toInt()); if (a > m) m = a }
            return m
        }

        /**
         * 按底噪自适应计算增益。
         *
         * 用「人声能量分位数」而非峰值：峰值易被爆音带偏，
         * 而稳态的人声会让峰值和 RMS 同量级，用分位数更稳。
         */
        private fun computeGain(pcm: ShortArray, mean: Double): Pair<Double, String> {
            if (pcm.isEmpty()) return 1.0 to "空输入"
            // 20ms 帧的 RMS，取分位数
            val frame = 320
            val frames = ArrayList<Double>(pcm.size / frame + 1)
            var i = 0
            while (i + frame <= pcm.size) {
                var acc = 0.0
                for (k in i until i + frame) {
                    val d = pcm[k] - mean
                    acc += d * d
                }
                frames.add(kotlin.math.sqrt(acc / frame))
                i += frame
            }
            if (frames.size < 5) {
                // 太短，退回峰值法
                var peak = 0.0
                for (x in pcm) {
                    val d = (x - mean).let { if (it < 0) -it else it }.toDouble()
                    if (d > peak) peak = d
                }
                if (peak < 1.0) return 1.0 to "静音"
                val g = (TARGET_PEAK / peak).coerceAtMost(MAX_GAIN)
                return g to "短输入，按峰值"
            }
            val sorted = frames.sorted()
            fun pct(p: Double) = sorted[(sorted.size * p).toInt().coerceIn(0, sorted.size - 1)]
            val noise = pct(0.20).coerceAtLeast(0.5)   // 底噪：20 分位
            val voice = pct(0.90)                      // 人声：90 分位
            if (voice < MIN_SNR * noise) {
                // 信噪比不足：按底噪抬高到目标信噪比
                val want = MIN_SNR * noise * 4
                val g = (want / voice).coerceAtMost(MAX_GAIN)
                return g to "信噪比不足(voice=${"%.0f".format(voice)} noise=${"%.0f".format(noise)})"
            }
            val peak = peakOf(pcm).toDouble()
            return when {
                peak < TARGET_PEAK -> (TARGET_PEAK / peak).coerceAtMost(MAX_GAIN) to "峰值偏低"
                else -> 1.0 to "电平正常"
            }
        }
    }
}