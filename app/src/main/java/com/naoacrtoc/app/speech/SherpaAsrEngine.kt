package com.naoacrtoc.app.speech

import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.OfflineStream
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import com.naoacrtoc.core.speech.AsrEngine
import com.naoacrtoc.core.speech.ModelMissingException
import com.naoacrtoc.core.util.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * sherpa-onnx 离线 ASR 实现（ADR-004 / F-06）。
 *
 * **现役形制 C —— SenseVoice-Small int8 多语句**（DEF-20 / 2026-10-27 用户裁决
 * 「主要识别英文要高」+「每个功能模块只安装一个」）：
 *   `model.int8.onnx` + `tokens.txt`（CTC，非自回归；输入语言槽显式指定）
 *
 * 为什么换掉 zipformer-zh-en（形制 B，`asr/multi`，已退役）
 * ------------------------------------------------------
 * 实测（同一段真机英文录音，主机 sherpa-onnx 1.13.8 与设备同解）：
 *   zipformer-zh-en → 「对应的咖啡」（**中英双语模型在退化音质上倒向中文**）
 *   SenseVoice(en) → 「Here in the cafe.」（正确英文）
 * 该用户对话史全为英文输入（ARE YOU OK / WHERE YOU ARE / …），
 * 旧模型把英文声学硬解成中文同音字 = 主诉「答非所问」的根因。
 *
 * 形制 B（transducer 三件套）保留**检测分支**用于回滚（目录里是
 * encoder/decoder/joiner 时走旧路径），但打包与设备装配只装一份。
 *
 * **禁止**回落到系统 [android.speech.SpeechRecognizer]（ADR-006 / F-02）。
 */
class SherpaAsrEngine(
    override var engineId: String = ENGINE_ID,
    override var supportedLanguages: Set<String> = setOf("zh", "en"),
    /**
     * SenseVoice 语言槽（DEF-20 用户裁决默认 auto）：
     * `auto` / `zh` / `en` / `ja` / `ko` / `yue`。
     * 实测注记：`auto` 在退化音质英文上弱于显式 `en`（「in the咖fe」vs
     * 「Here in the cafe.」），故设置页保留可切换面。
     */
    var language: String = "auto",
) : AsrEngine {

    private var recognizer: OfflineRecognizer? = null
    private var stream: OfflineStream? = null

    override suspend fun load(modelDir: File) {
        withContext(Dispatchers.IO) {
            val svModel = File(modelDir, "model.int8.onnx")
            if (svModel.isFile) {
                // 形制 C：SenseVoice-Small（CTC）。语言槽由 [language] 显式给出。
                requireFiles(modelDir, "model.int8.onnx", "tokens.txt")
                engineId = ENGINE_ID
                supportedLanguages = setOf("zh", "en", "ja", "ko", "yue")
                val modCfg = OfflineModelConfig(
                    senseVoice = OfflineSenseVoiceModelConfig(
                        model = svModel.absolutePath,
                        language = language,
                        useInverseTextNormalization = true,
                    ),
                    tokens = File(modelDir, "tokens.txt").absolutePath,
                    // DEF-20 实测：SD835 默认线程数 RTF≈0.54（2.64s 音频 1.4s）；
                    // 4 线程为 835 大小核平衡点（与 TTS/LLM 侧同口径）。
                    numThreads = 4,
                )
                val cfg = OfflineRecognizerConfig(
                    featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
                    modelConfig = modCfg,
                )
                recognizer = OfflineRecognizer(null, cfg).also {
                    stream = it.createStream()
                }
                AppLog.i(TAG, "ASR 就绪: ${modelDir.name} 形制=SenseVoice lang=$language")
            } else {
                // 形制 B（回滚面）：中英双语 transducer。int8 encoder/joiner + fp32 decoder
                requireFiles(
                    modelDir,
                    "encoder.int8.onnx", "decoder.onnx", "joiner.int8.onnx", "tokens.txt",
                )
                engineId = TRANSDUCER_ENGINE_ID
                supportedLanguages = setOf("zh", "en")
                val modCfg = OfflineModelConfig(
                    transducer = OfflineTransducerModelConfig(
                        encoder = File(modelDir, "encoder.int8.onnx").absolutePath,
                        decoder = File(modelDir, "decoder.onnx").absolutePath,
                        joiner = File(modelDir, "joiner.int8.onnx").absolutePath,
                    ),
                    tokens = File(modelDir, "tokens.txt").absolutePath,
                )
                // 1.13.8 的 OfflineRecognizerConfig 无 numThreads 字段；
                // assetManager 可为 null（我们从绝对路径加载模型文件，不用 assets）。
                val cfg = OfflineRecognizerConfig(
                    featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
                    modelConfig = modCfg,
                    // DEF-15（2026-10-27）：greedy 单路径对短句/口音容错低；sherpa
                    // 官方对 transducer 推荐多路径 beam；maxActivePaths=4 为精度/
                    // 延迟平衡点。
                    decodingMethod = "modified_beam_search",
                    maxActivePaths = 4,
                )
                recognizer = OfflineRecognizer(null, cfg).also {
                    stream = it.createStream()
                }
                AppLog.i(TAG, "ASR 就绪: ${modelDir.name} 形制=transducer(退役回滚面) langs=$supportedLanguages")
            }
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
        /** 现役 SenseVoice-Small 路由 ID；AppRouteRegistry 只按这一条装配。 */
        const val ENGINE_ID = "sherpa-sensevoice-small-int8"

        /** 退役 zipformer 回滚面的独立路由 ID，绝不与现役 ID 混用。 */
        const val TRANSDUCER_ENGINE_ID = "sherpa-zipformer-zh-en-trans"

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