package com.naoacrtoc.app.speech

import android.content.Context
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsPocketModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsSupertonicModelConfig
import com.naoacrtoc.core.speech.TtsEngine
import com.naoacrtoc.core.util.AppLog
import com.naoacrtoc.core.util.LogPrivacy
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
        val root = ModelPaths.root(ctx).resolve("tts")
        AppLog.i(TAG, "=== TTS 引擎对比开始 root=${root.name} ===")

        // 1. VITS aishell3（ADR-019：打包退役——资产缺失即跳过，档位可经构建侧 push 复用基准面）
        if (File(root, "vits-aishell3/model.onnx").isFile) {
            bench("VITS-zh", File(root, "vits-aishell3"), ZH, EN, ::buildVits)
        } else {
            AppLog.w(TAG, "VITS-zh 退役跳过（ADR-019：打包面已删；基准面需手动 push）")
        }
        // 2. Kokoro multi-lang v1_0（fp32，310MB，已知慢）
        bench("KOKORO", File(root, "kokoro-multi-lang-v1_0"), ZH, EN, ::buildKokoro)
        // 2b. Kokoro int8 诊断：逐参数排查 NaN 来源
        diagInt8(File(root, "kokoro-int8-multi-lang-v1_1"))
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

        // —— ADR-020 候选档（音质升一量级实测；F-09 条款四：缺 RTF/CER 实测不得进默认档）——
        // 候选A：Kokoro fp16（weights-only 转换产物命名 model.onnx——生产装载器二选一逻辑直接命中）
        if (File(root, "kokoro-multi-lang-v1_1-fp16/model.onnx").isFile) {
            bench("KOKORO-v1_1-fp16", File(root, "kokoro-multi-lang-v1_1-fp16"), ZH, EN, ::buildKokoroFp16)
        } else {
            AppLog.w(TAG, "KOKORO-v1_1-fp16 候选跳过：目录缺失（tools/convert-kokoro-fp16.py + adb push）")
        }
        // 候选B：MeloTTS zh_en fp32（170MB，单一女声 sid=0 双语）
        if (File(root, "vits-melo-tts-zh_en/model.onnx").isFile) {
            bench("MELO-zh_en-fp32", File(root, "vits-melo-tts-zh_en"), ZH, EN, ::buildMelo)
        } else {
            AppLog.w(TAG, "MELO-zh_en-fp32 候选跳过：目录缺失（fetch-models tts-melo + adb push）")
        }
        // 候选B'：MeloTTS int8（133MB——骁龙835 现实入选面）
        if (File(root, "vits-melo-tts-zh_en/model.int8.onnx").isFile) {
            bench(
                "MELO-zh_en-int8",
                File(root, "vits-melo-tts-zh_en"), ZH, EN,
            ) { buildMelo(it, "model.int8.onnx") }
        } else {
            AppLog.w(TAG, "MELO-zh_en-int8 候选跳过：int8 文件缺失")
        }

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

    /**
     * int8 NaN 诊断：单变量对照，判断是「引擎整体不兼容」还是「某个参数问题」。
     */
    private suspend fun diagInt8(dir: File) {
        if (!dir.isDirectory) return
        try {
            val tts = buildKokoroInt8(dir)
            AppLog.i(TAG, "KOKORO-int8 加载成功 sr=${tts.sampleRate()} spk=${tts.numSpeakers()}")
            for ((label, txt, sid) in listOf(
                Triple("sid=3 中文短句", "今天天气很好", 3),
                Triple("sid=0 英文短句", "hello there", 0),
                Triple("sid=50 中文长句", "小米的核心价值观是什么答案是真诚热爱", 50),
            )) {
                val a = tts.generate(txt, sid, 1.0f)
                val f = a.samples
                var nan = 0; var mx = 0f
                for (v in f) { if (v.isNaN() || v.isInfinite()) nan++; else if (kotlin.math.abs(v) > mx) mx = kotlin.math.abs(v) }
                AppLog.i(
                    TAG,
                    "int8 $label: 样本=${f.size} NaN/Inf=$nan 峰值=${"%.4f".format(mx)} " +
                        if (nan > 0) "→ 输出损坏" else "→ 正常",
                )
            }
        } catch (e: Throwable) {
            AppLog.e(TAG, "int8 诊断异常 code=${LogPrivacy.errorCode(e)}")
        }
    }

    private fun buildKokoroInt8(dir: File) = OfflineTts(
        null,
        OfflineTtsConfig(
            model = OfflineTtsModelConfig(
                kokoro = com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig(
                    model = f(dir, "model.int8.onnx"),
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

    /**
     * ADR-020 候选A 构建器：Kokoro fp16（生产同构——dictDir + us-en/zh 双 lexicon join，
     * 区别于 buildKokoro 老对照面（无 dictDir））。模型文件命名 model.onnx。
     */
    private fun buildKokoroFp16(dir: File) = OfflineTts(
        null,
        OfflineTtsConfig(
            model = OfflineTtsModelConfig(
                kokoro = com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig(
                    model = f(dir, "model.onnx"),
                    voices = f(dir, "voices.bin"),
                    tokens = f(dir, "tokens.txt"),
                    dataDir = f(dir, "espeak-ng-data"),
                    lexicon = listOf("lexicon-us-en.txt", "lexicon-zh.txt")
                        .map { File(dir, it).absolutePath }
                        .filter { File(it).exists() }
                        .joinToString(","),
                    dictDir = f(dir, "dict"),
                ),
                numThreads = 4,
            ),
            ruleFsts = listOf("date-zh.fst", "number-zh.fst", "phone-zh.fst")
                .map { File(dir, it).absolutePath }.filter { File(it).exists() }
                .joinToString(","),
            maxNumSentences = 1,
        ),
    )

    /**
     * ADR-020 候选B 构建器：MeloTTS zh-en（VITS 族变体——无独立 lexicon.txt，
     * 音素经 tokens+jieba dict；FST 四件在模型根目录 → ruleFsts）。
     * [modelFile] 默认 fp32；int8 候选经参数换名复用。
     */
    private fun buildMelo(dir: File, modelFile: String = "model.onnx") = OfflineTts(
        null,
        OfflineTtsConfig(
            model = OfflineTtsModelConfig(
                vits = com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig(
                    model = f(dir, modelFile),
                    // DEF-19（2026-10-27）：官方 MeloTTS 装载必须带 lexicon——
                    // 漏传时中文输出空/0.1s 假音频（本轮实测 CER=1.00 空听）。
                    lexicon = f(dir, "lexicon.txt"),
                    tokens = f(dir, "tokens.txt"),
                    dictDir = f(dir, "dict"),
                ),
                numThreads = 4,
            ),
            ruleFsts = listOf("date.fst", "number.fst", "phone.fst", "new_heteronym.fst")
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
        if (!dir.isDirectory) { AppLog.w(TAG, "$name 跳过：目录缺失"); return }
        var tts: OfflineTts? = null
        try {
            tts = build(dir)
            val sr = tts.sampleRate()
            val speakers = tts.numSpeakers()

            val engine = tts
            // Kokoro v1.1-zh 的音色分区：0-2 英文女声 / 3-57 中文女声 / 58-102 中文男声。
            // 中文必须用 sid >= 3，否则会落到英文音色上——对纯中文会产出 NaN/空音频。
            val zhSid = if (speakers > 54) 3 else 0
            val enSid = 0
            fun time(text: String, sid: Int): Triple<Long, Int, Double> {
                synth(engine, text, sid)                  // 预热
                val t0 = System.currentTimeMillis()
                val p = synth(engine, text, sid)
                val ms = System.currentTimeMillis() - t0
                if (p.isEmpty()) return Triple(ms, 0, Double.NaN)
                val audioSec = p.size.toDouble() / sr
                return Triple(ms, p.size, ms / 1000.0 / audioSec)
            }

            val (zhMs, zhN, zhRtf) = time(zh, zhSid)
            val (enMs, enN, enRtf) = time(en, enSid)
            AppLog.i(TAG, "$name 使用 sid: ZH=$zhSid EN=$enSid（共 $speakers 音色）")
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
            AppLog.e(TAG, "$name FAIL code=${LogPrivacy.errorCode(e)}")
        } finally {
            tts = null
        }
    }

    private fun synth(tts: OfflineTts, text: String, sid: Int): ShortArray {
        val a = tts.generate(text, sid, 1.0f)
        val f = a.samples
        var peak = 0f
        var bad = 0
        for (v in f) {
            if (v.isNaN() || v.isInfinite()) { bad++; continue }
            val absV = abs(v); if (absV > peak) peak = absV
        }
        // 全 NaN/峰值异常时不要硬转：roundToInt(NaN) 会抛 IllegalArgumentException
        // 并把整轮评测打断。这里显式短路，让上层看到"空音频"而不是崩溃。
        if (peak <= 0f || bad > f.size / 4) return ShortArray(0)
        val gain = 0.95f / peak
        return ShortArray(f.size) {
            val v = f[it]
            if (v.isNaN() || v.isInfinite()) 0
            else (v * gain * 32767f).roundToInt().coerceIn(-32768, 32767).toShort()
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