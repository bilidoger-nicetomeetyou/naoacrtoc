package com.naoacrtoc.app.speech

import android.content.Context
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsPocketModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsSupertonicModelConfig
import com.naoacrtoc.core.speech.TtsEngine
import com.naoacrtoc.core.util.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * TTS 引擎横向对比探针。
 *
 * 目的：为 ADR-010（F-09）提供**质量与实时性兼顾**的选型依据，
 * 而不是像此前那样只按"哪个质量好"排序。
 *
 * 入口：`adb shell am start -n com.naoacrtoc.app/.MainActivity --ez ttsbench true`
 *
 * 输出每引擎：采样率 / 合成耗时 / 音频时长 / RTF / 判定 / 中文可用性。
 */
object TtsBench {
    private const val TAG = "TtsBench"

    private const val ZH = "小米的核心价值观是什么？答案是真诚热爱！"
    private const val EN = "I am your desktop pet, fully offline and always by your side."

    suspend fun run(ctx: Context) = withContext(Dispatchers.IO) {
        val root = SpeechSelfTest.root(ctx).resolve("tts")
        AppLog.i(TAG, "=== TTS 引擎对比开始 root=$root ===")

        // 1. VITS aishell3（当前默认，中文）
        bench("VITS-zh", File(root, "vits-aishell3"), ZH, EN, ::buildVits)
        // 2. Kokoro multi-lang v1_0（fp32，310MB，已知慢）
        bench("KOKORO", File(root, "kokoro-multi-lang-v1_0"), ZH, EN, ::buildKokoro)
        // 3. Supertonic int8（宣称 167× 实时）
        bench(
            "SUPERTONIC",
            File(root, "sherpa-onnx-supertonic-tts-int8-2026-03-06"),
            ZH, EN, ::buildSupertonic,
        )
        // 4. Pocket int8
        bench(
            "POCKET",
            File(root, "sherpa-onnx-pocket-tts-int8-2026-01-26"),
            ZH, EN, ::buildPocket,
        )

        AppLog.i(TAG, "=== TTS 引擎对比结束 ===")
    }

    private fun buildVits(dir: File) = OfflineTts(
        null,
        OfflineTtsConfig(
            model = OfflineTtsModelConfig(
                vits = com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig(
                    model = f(dir, "model.onnx"),
                    lexicon = f(dir, "lexicon.txt"),
                    tokens = f(dir, "tokens.txt"),
                    dictDir = f(dir, "dict"),
                ),
            ),
            ruleFars = f(dir, "rule.far"),
            maxNumSentences = 1,
        ),
    )

    private fun buildKokoro(dir: File) = OfflineTts(
        null,
        OfflineTtsConfig(
            model = OfflineTtsModelConfig(
                kokoro = com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig(
                    model = f(dir, "model.onnx"),
                    voices = f(dir, "voices.bin"),
                    tokens = f(dir, "tokens.txt"),
                    dataDir = f(dir, "espeak-ng-data"),
                    lexicon = f(dir, "lexicon-zh.txt"),
                ),
            ),
            ruleFsts = listOf("date-zh.fst", "number-zh.fst", "phone-zh.fst")
                .map { File(dir, it).absolutePath }.filter { File(it).exists() }
                .joinToString(","),
            maxNumSentences = 1,
        ),
    )

    private fun buildSupertonic(dir: File) = OfflineTts(
        null,
        OfflineTtsConfig(
            model = OfflineTtsModelConfig(
                supertonic = OfflineTtsSupertonicModelConfig(
                    durationPredictor = f(dir, "duration_predictor.int8.onnx"),
                    textEncoder = f(dir, "text_encoder.int8.onnx"),
                    vectorEstimator = f(dir, "vector_estimator.int8.onnx"),
                    vocoder = f(dir, "vocoder.int8.onnx"),
                    ttsJson = f(dir, "tts.json"),
                    unicodeIndexer = f(dir, "unicode_indexer.bin"),
                    voiceStyle = f(dir, "voice.bin"),
                ),
            ),
            maxNumSentences = 1,
        ),
    )

    private fun buildPocket(dir: File) = OfflineTts(
        null,
        OfflineTtsConfig(
            model = OfflineTtsModelConfig(
                pocket = OfflineTtsPocketModelConfig(
                    lmFlow = f(dir, "lm_flow.int8.onnx"),
                    lmMain = f(dir, "lm_main.int8.onnx"),
                    encoder = f(dir, "encoder.onnx"),
                    decoder = f(dir, "decoder.int8.onnx"),
                    textConditioner = f(dir, "text_conditioner.onnx"),
                    vocabJson = f(dir, "vocab.json"),
                    tokenScoresJson = f(dir, "token_scores.json"),
                ),
            ),
            maxNumSentences = 1,
        ),
    )

    private fun f(dir: File, name: String) = File(dir, name).absolutePath

    private suspend fun bench(
        name: String,
        dir: File,
        zh: String,
        en: String,
        build: (File) -> OfflineTts,
    ) {
        if (!dir.isDirectory) { AppLog.w(TAG, "$name 跳过：目录缺失 $dir"); return }
        var tts: OfflineTts? = null
        try {
            tts = build(dir)
            val sr = tts.sampleRate()
            val speakers = tts.numSpeakers()

            val engine = tts
            fun time(text: String): Triple<Long, Int, Double> {
                synth(engine, text, 0)                     // 预热
                val t0 = System.currentTimeMillis()
                val p = synth(engine, text, 0)
                val ms = System.currentTimeMillis() - t0
                val audioSec = p.size.toDouble() / sr
                return Triple(ms, p.size, ms / 1000.0 / audioSec)
            }

            val (zhMs, zhN, zhRtf) = time(zh)
            val (enMs, enN, enRtf) = time(en)
            val zhOk = hasAudio(zhN, sr)
            val enOk = hasAudio(enN, sr)

            AppLog.i(
                TAG,
                "$name sr=$sr spk=$speakers | " +
                    "ZH ${zhMs}ms/${"%.2f".format(zhN / sr.toDouble())}s RTF=${"%.2f".format(zhRtf)}${if (zhOk) "" else "(空!)"} " +
                    "| EN ${enMs}ms/${"%.2f".format(enN / sr.toDouble())}s RTF=${"%.2f".format(enRtf)}${if (enOk) "" else "(空!)"} " +
                    "| ${verdict(zhRtf)}",
            )
        } catch (e: Throwable) {
            AppLog.e(TAG, "$name FAIL ${e::class.java.simpleName}: ${e.message}")
        } finally {
            tts = null
        }
    }

    private fun synth(tts: OfflineTts, text: String, sid: Int): ShortArray {
        val a = tts.generate(text, sid, 1.0f)
        val f = a.samples
        var peak = 0f
        for (v in f) { val absV = abs(v); if (absV > peak) peak = absV }
        val gain = if (peak > 0f) 0.95f / peak else 1f
        return ShortArray(f.size) {
            (f[it] * gain * 32767f).roundToInt().coerceIn(-32768, 32767).toShort()
        }
    }

    /** 粗略判据：音频过短说明没真正出声音（OOV 时会退化成极短片段） */
    private fun hasAudio(n: Int, sr: Int): Boolean = n > sr / 20

    private fun verdict(rtf: Double) = when {
        rtf < 0.5 -> "优秀(远快于实时)"
        rtf < 1.0 -> "良好(实时)"
        rtf < 2.0 -> "偏慢"
        rtf < 5.0 -> "慢"
        else -> "不可用于对话"
    }
}