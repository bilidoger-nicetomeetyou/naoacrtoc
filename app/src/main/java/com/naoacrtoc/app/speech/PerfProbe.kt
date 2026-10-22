package com.naoacrtoc.app.speech

import android.content.Context
import com.naoacrtoc.core.speech.AsrEngine
import com.naoacrtoc.core.speech.TtsEngine
import com.naoacrtoc.core.util.AppLog
import com.naoacrtoc.llamacpp.LlamaBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 性能探针（真机专用）。
 *
 * 用途：把「感觉够快」变成**可比较的数字**，为 F-07 语种路由与引擎选型提供依据。
 * 入口：`adb shell am start -n com.naoacrtoc.app/.MainActivity --ez perf true`
 *
 * 输出（logcat tag = `PerfProbe`）：
 *   LLM<n>tok/s、prefill_ms、TTS 各引擎 RTF、ASR RTF
 *
 * RTF（real-time factor）= 合成耗时 / 音频时长。< 1 表示快于实时。
 */
object PerfProbe {
    private const val TAG = "PerfProbe"
    private const val PROMPT =
        "<|im_start|>system\n你是一个简洁的桌面宠物助手。<|im_end|>\n" +
            "<|im_start|>user\n用一句话介绍你自己。<|im_end|>\n" +
            "<|im_start|>assistant\n"

    suspend fun run(ctx: Context) = withContext(Dispatchers.IO) {
        val root = ModelPaths.root(ctx)
        AppLog.i(TAG, "=== 性能探针开始 ===")

        probeLlm(File(root, "llm/" + ModelInstaller.LLM_GGUF))
        probeTts("VITS", { SherpaVitsTtsEngine() }, File(root, "tts/vits-aishell3"), SAMPLE_ZH)
        probeTts("KOKORO", { SherpaKokoroTtsEngine() }, File(root, "tts/kokoro-multi-lang-v1_0"), SAMPLE_ZH)
        probeAsr(File(root, "asr/multi")) // D-ASR-01：唯一 ASR 档（中英双语 transducer）

        AppLog.i(TAG, "=== 性能探针结束 ===")
    }

    /** 固定同一段文本，保证跨引擎可比 */
    private const val SAMPLE_ZH = "小米的核心价值观是什么？答案是真诚热爱！"

    /** LLM 线程数扫描：找这台设备的最佳点 */
    private val LLM_THREADS = listOf(2, 4, 6)

    private fun probeLlm(gguf: File) {
        if (!gguf.isFile) { AppLog.w(TAG, "LLM 跳过：GGUF 缺失"); return }
        for (threads in LLM_THREADS) {
            val bridge = LlamaBridge()
            try {
                bridge.loadModel(gguf.absolutePath, nCtx = 2048, nThreads = threads)
                val t0 = System.currentTimeMillis()
                bridge.prefill(PROMPT)
                val prefillMs = System.currentTimeMillis() - t0

                var n = 0
                val t1 = System.currentTimeMillis()
                bridge.generate(maxTokens = 48, temperature = 0.7f) { n++ }
                val genMs = System.currentTimeMillis() - t1
                val tps = if (genMs > 0) n * 1000.0 / genMs else 0.0
                AppLog.i(
                    TAG,
                    "LLM threads=$threads prefill=${prefillMs}ms gen=${n}tok/${genMs}ms " +
                        "%.2f tok/s".format(tps),
                )
            } catch (e: Throwable) {
                AppLog.e(TAG, "LLM threads=$threads 失败 ${e::class.java.simpleName}: ${e.message}")
            } finally {
                bridge.unload(); bridge.releaseCallback()
            }
        }
    }

    private suspend fun probeTts(name: String, factory: () -> TtsEngine, dir: File, text: String) {
        if (!dir.isDirectory) { AppLog.w(TAG, "$name 跳过：目录缺失"); return }
        val engine = factory()
        try {
            engine.load(dir)
            val sr = sampleRateOf(engine)
            // 首轮预热（JIT/缓存），第二轮才计时
            runCatching { engine.synthesize(text, null) }
            val t0 = System.currentTimeMillis()
            val pcm = engine.synthesize(text, null)
            val ms = System.currentTimeMillis() - t0
            val audioSec = pcm.size.toDouble() / sr
            val rtf = ms / 1000.0 / audioSec
            AppLog.i(
                TAG,
                "$name sr=$sr 合成=${ms}ms 音频=${"%.2f".format(audioSec)}s " +
                    "RTF=${"%.2f".format(rtf)} ${verdict(rtf)}",
            )
        } catch (e: Throwable) {
            AppLog.e(TAG, "$name 失败 ${e::class.java.simpleName}: ${e.message}")
        } finally {
            engine.close()
        }
    }

    private suspend fun probeAsr(dir: File) {
        if (!dir.isDirectory) { AppLog.w(TAG, "ASR 跳过：目录缺失"); return }
        val engine = SherpaAsrEngine()
        try {
            engine.load(dir)
            // 用 TTS 产出的固定波形做输入，保证可重复
            val tts = SherpaVitsTtsEngine()
            tts.load(File(dir.parentFile.parentFile, "tts/vits-aishell3"))
            val raw = tts.synthesize(SAMPLE_ZH, null)
            tts.close()
            val pcm = upsample8kTo16k(raw)

            val t0 = System.currentTimeMillis()
            engine.accept(pcm)
            val text = engine.finish()
            val ms = System.currentTimeMillis() - t0
            val audioSec = pcm.size / 16_000.0
            AppLog.i(
                TAG,
                "ASR ${ms}ms / ${"%.2f".format(audioSec)}s  RTF=${"%.2f".format(ms / 1000.0 / audioSec)} " +
                    "文本=[$text]",
            )
        } catch (e: Throwable) {
            AppLog.e(TAG, "ASR 失败 ${e::class.java.simpleName}: ${e.message}")
        } finally {
            engine.close()
        }
    }

    private fun sampleRateOf(engine: TtsEngine): Int =
        if (engine is SherpaVitsTtsEngine) SherpaVitsTtsEngine.SAMPLE_RATE
        else SherpaKokoroTtsEngine.SAMPLE_RATE

    private fun verdict(rtf: Double) = when {
        rtf < 1.0 -> "实时可用"
        rtf < 2.0 -> "偏慢（建议句级并行掩盖）"
        else -> "**不可用于对话**"
    }

    private fun upsample8kTo16k(input: ShortArray): ShortArray {
        val step = 0.5
        val out = ShortArray(input.size * 2)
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
}