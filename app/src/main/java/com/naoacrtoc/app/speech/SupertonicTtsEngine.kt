package com.naoacrtoc.app.speech

import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsSupertonicModelConfig
import com.naoacrtoc.core.speech.ModelMissingException
import com.naoacrtoc.core.speech.TtsEngine
import com.naoacrtoc.core.util.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Supertonic TTS（int8，81MB）。
 *
 * 实测定位（一加5T/骁龙835）：
 *   RTF 0.91~1.02 —— 英文实时、中文接近实时，**比 Kokoro 快约 7 倍**
 *   44.1kHz，10 个音色
 *
 * 官方语种表为 en/ko/es/pt/fr（不含中文），但实测可输出中文，
 * 发音清晰度由 `TtsQuality` 用 ASR 回环 CER 量化后再决定是否进默认档。
 *
 * 模型目录必需文件：
 *   duration_predictor.int8.onnx / text_encoder.int8.onnx /
 *   vector_estimator.int8.onnx / vocoder.int8.onnx /
 *   tts.json / unicode_indexer.bin / voice.bin
 */
class SupertonicTtsEngine(
    override val engineId: String = ENGINE_ID,
) : TtsEngine {

    private var tts: OfflineTts? = null

    // D-ROUTE-01 能力声明：官方语种表 en/ko/es/pt/fr（实测中文可输出，但按官方契约
    // 声明路由能力；zh 实测面=注记，不宣称支持）
    override val supportedLanguages: Set<String> = setOf("en", "ko", "es", "pt", "fr")
    override val nativeSampleRate: Int = SAMPLE_RATE

    override val voices: Map<String, String> =
        (0 until NUM_SPEAKERS).associate { it.toString() to "voice-$it" }

    override suspend fun load(modelDir: File) {
        withContext(Dispatchers.IO) {
            requireFiles(
                modelDir,
                "duration_predictor.int8.onnx", "text_encoder.int8.onnx",
                "vector_estimator.int8.onnx", "vocoder.int8.onnx",
                "tts.json", "unicode_indexer.bin", "voice.bin",
            )
            val cfg = OfflineTtsConfig(
                model = OfflineTtsModelConfig(
                    supertonic = OfflineTtsSupertonicModelConfig(
                        durationPredictor = f(modelDir, "duration_predictor.int8.onnx"),
                        textEncoder = f(modelDir, "text_encoder.int8.onnx"),
                        vectorEstimator = f(modelDir, "vector_estimator.int8.onnx"),
                        vocoder = f(modelDir, "vocoder.int8.onnx"),
                        ttsJson = f(modelDir, "tts.json"),
                        unicodeIndexer = f(modelDir, "unicode_indexer.bin"),
                        voiceStyle = f(modelDir, "voice.bin"),
                    ),
                ),
                maxNumSentences = 1,
            )
            tts = OfflineTts(null, cfg)
            AppLog.i(
                TAG,
                "Supertonic 就绪: ${modelDir.name} sr=${tts?.sampleRate()} spk=${tts?.numSpeakers()}",
            )
        }
    }

    override fun close() {
        tts = null
    }

    override suspend fun synthesize(text: String, voiceId: String?): ShortArray =
        withContext(Dispatchers.IO) {
            val engine = tts ?: throw ModelMissingException(engineId, "未加载")
            val sid = voiceId?.toIntOrNull() ?: 0
            val a = engine.generate(text, sid, SPEED)
            val arr = a.samples
            var peak = 0f
            for (v in arr) { val av = abs(v); if (av > peak) peak = av }
            val gain = if (peak > 0f) 0.95f / peak else 1f
            ShortArray(arr.size) {
                (arr[it] * gain * 32767f).roundToInt().coerceIn(-32768, 32767).toShort()
            }
        }

    private fun f(dir: File, name: String) = File(dir, name).absolutePath

    private fun requireFiles(dir: File, vararg names: String) {
        names.forEach {
            val file = File(dir, it)
            if (!file.exists() || file.length() == 0L) {
                throw ModelMissingException(engineId, "${file.absolutePath} 缺失")
            }
        }
    }

    companion object {
        const val ENGINE_ID = "sherpa-supertonic-int8"
        const val SAMPLE_RATE = 44_100
        const val NUM_SPEAKERS = 10
        const val SPEED = 1.0f
        private const val TAG = "SupertonicTts"
    }
}