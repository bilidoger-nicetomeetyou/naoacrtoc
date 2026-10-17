package com.naoacrtoc.app.speech

import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.naoacrtoc.core.speech.ModelMissingException
import com.naoacrtoc.core.speech.TtsEngine
import com.naoacrtoc.core.util.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * sherpa-onnx Kokoro multi-lang TTS 实现（ADR-004 / F-06）。
 *
 * 模型目录（`kokoro-multi-lang-v1_0`）必需文件：
 *   model.onnx / voices.bin / tokens.txt / lexicon-zh.txt /
 *   dict/ / espeak-ng-data/ / date-zh.fst / number-zh.fst / phone-zh.fst
 *
 * **禁止**回落到系统 [android.speech.tts.TextToSpeech]（ADR-006 / F-02）。
 *
 * 输出采样率固定 **24kHz**（见 VOICE.md 音频格式约定，勿改为 16k）。
 */
class SherpaKokoroTtsEngine(
    override val engineId: String = ENGINE_ID,
) : TtsEngine {

    private var tts: OfflineTts? = null

    override val voices: Map<String, String> = mapOf(
        "0" to "af_alloy", "1" to "af_aoede", "2" to "af_bella", "3" to "af_heart",
        "4" to "af_jessica", "5" to "af_kore", "6" to "af_nicole", "7" to "af_nova",
        "8" to "af_river", "9" to "af_sarah", "10" to "af_sky",
        "19" to "am_santa",
        // 中文音色（ADR-007：TTS 按输出文本实际语种选音色）
        "45" to "zf_xiaobei", "46" to "zf_xiaoni", "47" to "zf_xiaoxiao",
        "48" to "zf_xiaoyi",
        "49" to "zm_yunjian", "50" to "zm_yunxi", "51" to "zm_yunxia", "52" to "zm_yunyang",
    )

    override suspend fun load(modelDir: File) {
        withContext(Dispatchers.IO) {
            requireFiles(
                modelDir,
                "model.onnx", "voices.bin", "tokens.txt", "lexicon-zh.txt",
            )
            requireDir(modelDir, "dict")
            requireDir(modelDir, "espeak-ng-data")

            val fsts = listOf("date-zh.fst", "number-zh.fst", "phone-zh.fst")
                .map { File(modelDir, it).absolutePath }
                .filter { File(it).exists() }
                .joinToString(",")

            val kokoro = OfflineTtsKokoroModelConfig(
                model = File(modelDir, "model.onnx").absolutePath,
                voices = File(modelDir, "voices.bin").absolutePath,
                tokens = File(modelDir, "tokens.txt").absolutePath,
                dataDir = File(modelDir, "espeak-ng-data").absolutePath,
                lexicon = File(modelDir, "lexicon-zh.txt").absolutePath,
            )
            val cfg = OfflineTtsConfig(
                model = OfflineTtsModelConfig(kokoro = kokoro),
                ruleFsts = fsts,
                maxNumSentences = 1,
            )
            tts = OfflineTts(null, cfg)
            AppLog.i(TAG, "TTS 就绪: ${modelDir.name} sr=${tts?.sampleRate()} voices=${tts?.numSpeakers()}")
        }
    }

    override fun close() {
        tts = null
    }

    override suspend fun synthesize(text: String, voiceId: String?): ShortArray =
        withContext(Dispatchers.IO) {
            val engine = tts ?: throw ModelMissingException(engineId, "未加载")
            val sid = resolveSid(voiceId, text)
            val audio = engine.generate(text, sid, SPEED)
            val f = audio.samples
            // float(-1..1) → Short(16bit PCM)，并做峰值归一化避免削波
            var peak = 0f
            for (v in f) { val a = abs(v); if (a > peak) peak = a }
            val gain = if (peak > 0f) 0.95f / peak else 1f
            val out = ShortArray(f.size) { (f[it] * gain * 32767f).roundToInt().coerceIn(-32768, 32767).toShort() }
            AppLog.i(TAG, "合成 ${text.length} 字 → ${out.size} 采样 @${audio.sampleRate}Hz sid=$sid")
            out
        }

    override fun estimateDurationMs(text: String): Int {
        // 中文约 4.5 字/秒，英文约 14 字符/秒，取经验值
        val cjk = text.count { it.code in 0x4E00..0x9FFF }
        val other = text.length - cjk
        return ((cjk / 4.5 + other / 14.0) * 1000).toInt() + 120
    }

    /**
     * 语种 → 音色路由（ADR-007 / F-08）。
     * 含中日韩字符 → 中文音色；否则英文音色。
     */
    private fun resolveSid(requested: String?, text: String): Int {
        requested?.toIntOrNull()?.let { return it }
        val hasCjk = text.any { it.code in 0x3040..0x30FF || it.code in 0x4E00..0x9FFF || it.code in 0xAC00..0xD7AF }
        return if (hasCjk) DEFAULT_ZH_SID else DEFAULT_EN_SID
    }

    private fun requireFiles(dir: File, vararg names: String) {
        names.forEach { n ->
            val f = File(dir, n)
            if (!f.exists() || f.length() == 0L) {
                throw ModelMissingException(engineId, "${dir.absolutePath}/$n 缺失")
            }
        }
    }

    private fun requireDir(dir: File, name: String) {
        val d = File(dir, name)
        if (!d.isDirectory) throw ModelMissingException(engineId, "${d.absolutePath} 目录缺失")
    }

    companion object {
        const val ENGINE_ID = "sherpa-kokoro-multilang-v1_0"
        const val SAMPLE_RATE = 24_000
        const val DEFAULT_ZH_SID = 47   // zf_xiaoxiao
        const val DEFAULT_EN_SID = 5    // af_kore
        const val SPEED = 1.0f
        private const val TAG = "SherpaTts"
    }
}