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
 * 模型目录（`kokoro-multi-lang-v1_1`，103 音色 zh-en 混合，24kHz）必需文件：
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
        // kokoro-multi-lang-v1_1 官方 sid 表（sherpa docs）：0-1 af 美式女声，
        // 2 bf 英式女声，3-57 zf 中文女声，58-102 zm 中文男声（ADR-007：按语种选音色）
        "0" to "af_maple", "1" to "af_sol", "2" to "bf_vale",
        "3" to "zf_001", "4" to "zf_002", "5" to "zf_003",
        "58" to "zm_009", "59" to "zm_010",
    )

    override suspend fun load(modelDir: File) {
        withContext(Dispatchers.IO) {
            requireFiles(modelDir, "voices.bin", "tokens.txt", "lexicon-zh.txt")
            // 模型文件二选一：int8 包（kokoro-int8-multi-lang-v1_1）为 model.int8.onnx，
            // fp32 包为 model.onnx；同时存在优先 int8（老机型 RTF 显著更优）。
            val modelFile = listOf("model.int8.onnx", "model.onnx")
                .map { File(modelDir, it) }
                .firstOrNull { it.isFile && it.length() > 0L }
                ?: throw ModelMissingException(engineId, "${modelDir.absolutePath}/model(.int8).onnx 缺失")

            requireDir(modelDir, "dict")
            requireDir(modelDir, "espeak-ng-data")

            val fsts = listOf("date-zh.fst", "number-zh.fst", "phone-zh.fst")
                .map { File(modelDir, it).absolutePath }
                .filter { File(it).exists() }
                .joinToString(",")

            // 官方 v1_1 示例：lexicon 多文件逗号 join（us-en 在前，zh 在后）
            val lexicon = listOf("lexicon-us-en.txt", "lexicon-zh.txt")
                .map { File(modelDir, it).absolutePath }
                .filter { File(it).exists() }
                .joinToString(",")
            val kokoro = OfflineTtsKokoroModelConfig(
                model = modelFile.absolutePath,
                voices = File(modelDir, "voices.bin").absolutePath,
                tokens = File(modelDir, "tokens.txt").absolutePath,
                dataDir = File(modelDir, "espeak-ng-data").absolutePath,
                lexicon = lexicon,
                dictDir = File(modelDir, "dict").absolutePath,
            )
            val cfg = OfflineTtsConfig(
                model = OfflineTtsModelConfig(kokoro = kokoro, numThreads = 4),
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
        const val ENGINE_ID = "sherpa-kokoro-multilang-v1_1"
        const val SAMPLE_RATE = 24_000
        const val DEFAULT_ZH_SID = 47   // zf_083（v1_1 中文女声段 3-57）
        const val DEFAULT_EN_SID = 0    // af_maple（v1_1 英文女声段 0-1）
        const val SPEED = 1.0f
        private const val TAG = "SherpaTts"
    }
}