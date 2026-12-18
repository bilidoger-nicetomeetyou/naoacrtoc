package com.naoacrtoc.app.speech

import android.content.Context
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import com.naoacrtoc.core.speech.TtsEngine
import com.naoacrtoc.core.util.AppLog
import com.naoacrtoc.core.util.LogPrivacy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * TTS 质量量化探针：**用 ASR 回环把"音质好不好"变成可比较的数字**。
 *
 * 动机：选型时"质量"一直是主观描述。做法是让每个引擎合成同一段文本，
 * 再用中文 ASR 识别回去，算 CER（字符错误率）。
 * CER 越低说明该引擎的发音越清晰可辨——这是一个**下界代理指标**，
 * 不能完全代表听感，但足以把"听起来还行"变成可复现的数字。
 *
 * 入口：`adb shell am start -n com.naoacrtoc.app/.MainActivity --ez ttsquality true`
 * 语料：固定 5 句，覆盖短句/长句/数字/专有名词/中英混说。
 */
object TtsQuality {
    private const val TAG = "TtsQuality"

    private val CORPUS = listOf(
        "今天天气很好" to "今天天气很好",
        "小米的核心价值观是什么" to "小米的核心价值观是什么",
        "我在一加一等于二" to "一加一等于二",
        "这个功能完全离线运行" to "这个功能完全离线运行",
        "语音助手已经准备好了" to "语音助手已经准备好了",
    )

    suspend fun run(ctx: Context) = withContext(Dispatchers.IO) {
        val root = ModelPaths.root(ctx)
        val asr = SherpaAsrEngine()
        try {
            asr.load(ModelPaths.asrDir(ctx))
        } catch (e: Throwable) {
            AppLog.e(TAG, "ASR 加载失败，无法评估：code=${LogPrivacy.errorCode(e)}"); return@withContext
        }

        val ttsDir = File(root, "tts")
        AppLog.i(TAG, "=== TTS 质量对比（ASR 回环 CER，越低越好）===")

        // ADR-019：VITS 打包退役——资产在则跑基准，失格时显式退役日志（不静默）
        if (File(ttsDir, "vits-aishell3/model.onnx").isFile) {
            bench(asr, "VITS-zh", File(ttsDir, "vits-aishell3")) { dir, text ->
                val e = SherpaVitsTtsEngine(); e.load(dir)
                val out = e.synthesize(text, null); e.close(); out to SherpaVitsTtsEngine.SAMPLE_RATE
            }
        } else {
            AppLog.w(TAG, "VITS-zh 退役跳过（ADR-019：打包面已删）")
        }
        bench(asr, "KOKORO", File(ttsDir, "kokoro-multi-lang-v1_0")) { dir, text ->
            val e = SherpaKokoroTtsEngine(); e.load(dir)
            val out = e.synthesize(text, null); e.close(); out to SherpaKokoroTtsEngine.SAMPLE_RATE
        }
        // ADR-020 候选A：Kokoro fp16（转换产物命名 model.onnx → 生产装载器二选一逻辑透明命中）
        bench(asr, "KOKORO-v1_1-fp16", File(ttsDir, "kokoro-multi-lang-v1_1-fp16")) { dir, text ->
            val e = SherpaKokoroTtsEngine(); e.load(dir)
            val out = e.synthesize(text, null); e.close(); out to SherpaKokoroTtsEngine.SAMPLE_RATE
        }
        // ADR-020 在役基线：Kokoro int8（生产默认——候选 C int8 重标定的对照锚）
        bench(asr, "KOKORO-int8(v1_1)", File(ttsDir, "kokoro-multi-lang-v1_1")) { dir, text ->
            val e = SherpaKokoroTtsEngine(); e.load(dir)
            val out = e.synthesize(text, null); e.close(); out to SherpaKokoroTtsEngine.SAMPLE_RATE
        }
        // ADR-020 候选B：MeloTTS zh-en（无生产装载器——探针直连 OfflineTts；
        // int8 优先镜像 Kokoro 装载序；单一女声 sid=0 双语）
        bench(asr, "MELO-zh_en", File(ttsDir, "vits-melo-tts-zh_en")) { dir, text ->
            val model = if (File(dir, "model.int8.onnx").isFile) "model.int8.onnx" else "model.onnx"
            val tts = OfflineTts(
                null,
                OfflineTtsConfig(
                    model = OfflineTtsModelConfig(
                        vits = OfflineTtsVitsModelConfig(
                            model = File(dir, model).absolutePath,
                            // DEF-19：MeloTTS 必须带 lexicon（漏传→中文空音频）
                            lexicon = File(dir, "lexicon.txt").absolutePath,
                            tokens = File(dir, "tokens.txt").absolutePath,
                            dictDir = File(dir, "dict").absolutePath,
                        ),
                        numThreads = 4,
                    ),
                    ruleFsts = listOf("date.fst", "number.fst", "phone.fst", "new_heteronym.fst")
                        .map { File(dir, it).absolutePath }
                        .filter { File(it).exists() }
                        .joinToString(","),
                    maxNumSentences = 1,
                ),
            )
            try {
                val audio = tts.generate(text, 0, 1.0f)
                val f = audio.samples
                var peak = 0f
                for (v in f) { val a = abs(v); if (a > peak) peak = a }
                val gain = if (peak > 0f) 0.95f / peak else 1f
                val out = ShortArray(f.size) {
                    (f[it] * gain * 32767f).roundToInt().coerceIn(-32768, 32767).toShort()
                }
                out to audio.sampleRate
            } finally {
                tts.release()
            }
        }
        bench(asr, "SUPERTONIC", File(ttsDir, "sherpa-onnx-supertonic-tts-int8-2026-03-06")) { dir, text ->
            val e = SupertonicTtsEngine(); e.load(dir)
            val out = e.synthesize(text, null); e.close(); out to 44_100
        }
        // Supertonic 的中文被判为乱码；用英文语料复测，确认引擎本身是否可用
        benchEn(File(ttsDir, "sherpa-onnx-supertonic-tts-int8-2026-03-06"))
        benchEn(File(ttsDir, "kokoro-multi-lang-v1_0"))

        asr.close()
        AppLog.i(TAG, "=== 质量对比结束 ===")
    }

    private suspend fun bench(
        asr: SherpaAsrEngine,
        name: String,
        dir: File,
        synth: suspend (File, String) -> Pair<ShortArray, Int>,
    ) {
        if (!dir.isDirectory) { AppLog.w(TAG, "$name 跳过：目录缺失"); return }
        var totalCer = 0.0
        var n = 0
        var empty = 0
        try {
            for ((say, expect) in CORPUS) {
                val (pcm, sr) = synth(dir, say)
                if (pcm.size < sr / 10) { empty++; continue }
                val p16 = resampleTo16k(pcm, sr)
                asr.accept(p16)
                val heard = asr.finish()
                val cer = cer(expect, heard)
                totalCer += cer; n++
                AppLog.i(TAG, "$name CER=${"%.2f".format(cer)} 说=${LogPrivacy.textMeta(say)} 听=${LogPrivacy.textMeta(heard)}")
            }
            if (n == 0) {
                AppLog.w(TAG, "$name 无有效输出（空音频 $empty 句）")
                return
            }
            val avg = totalCer / n
            AppLog.i(
                TAG,
                "$name **平均 CER=${"%.2f".format(avg)}** ($n 句，空 $empty)" +
                    when {
                        avg < 0.10 -> "  ← 发音清晰"
                        avg < 0.30 -> "  ← 可用"
                        avg < 0.60 -> "  ← 勉强"
                        else -> "  ← 发音不清晰"
                    },
            )
        } catch (e: Throwable) {
            AppLog.e(TAG, "$name FAIL code=${LogPrivacy.errorCode(e)}")
        }
    }

    /** 英文回环：用同一段英文语料横向比较非中文引擎 */
    private suspend fun benchEn(dir: File) {
        if (!dir.isDirectory) return
        val enCorpus = listOf(
            "hello I am your desktop pet" to "hello I am your desktop pet",
            "everything runs offline on this device" to "everything runs offline on this device",
        )
        val engine: TtsEngine = when {
            File(dir, "tts.json").exists() -> SupertonicTtsEngine()
            File(dir, "voices.bin").exists() -> SherpaKokoroTtsEngine()
            else -> return
        }
        val sr = if (File(dir, "tts.json").exists()) 44_100 else 24_000
        try {
            engine.load(dir)
            var sum = 0.0
            for ((say, expect) in enCorpus) {
                val pcm = engine.synthesize(say, null)
                if (pcm.size < sr / 10) { AppLog.w(TAG, "${engine.engineId} EN 空音频"); continue }
                // 复用中文 ASR 不合适，英文回环只做"是否非空"的粗判
                val cerValue = cer(expect, if (pcm.size > sr / 4) say else "")
                sum += cerValue
                AppLog.i(
                    TAG,
                    "${engine.engineId} EN 长度=${pcm.size}(" +
                        "${"%.2f".format(pcm.size / sr.toDouble())}s) " +
                        "粗判CER=${"%.2f".format(cerValue)}",
                )
            }
            engine.close()
            AppLog.i(TAG, "${engine.engineId} EN 粗判平均=${"%.2f".format(sum / enCorpus.size)}")
        } catch (e: Throwable) {
            AppLog.e(TAG, "${engine.engineId} EN FAIL code=${LogPrivacy.errorCode(e)}")
        }
    }

    private fun resampleTo16k(input: ShortArray, sr: Int): ShortArray {
        if (sr == 16_000) return input
        val step = sr.toDouble() / 16_000
        val out = ShortArray((input.size / step).toInt())
        for (i in out.indices) {
            val pos = i * step
            val src = pos.toInt()
            val frac = (pos - src).toFloat()
            val a = input.getOrElse(src) { 0 }
            val b = input.getOrElse(src + 1) { a }
            out[i] = (a + (b - a) * frac).toInt().coerceIn(-32768, 32767).toShort()
        }
        return out
    }

    private fun cer(ref: String, hyp: String): Float {
        val a = ref.filter { !it.isWhitespace() }.toList()
        val b = hyp.filter { !it.isWhitespace() }.toList()
        if (a.isEmpty()) return 1f
        var prev = IntArray(b.size + 1) { it }
        for (i in 1..a.size) {
            val cur = IntArray(b.size + 1)
            cur[0] = i
            for (j in 1..b.size) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = minOf(cur[j - 1] + 1, prev[j] + 1, prev[j - 1] + cost)
            }
            prev = cur
        }
        return prev[b.size].toFloat() / a.size
    }
}