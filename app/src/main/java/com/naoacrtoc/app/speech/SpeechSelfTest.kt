package com.naoacrtoc.app.speech

import com.naoacrtoc.core.util.AppLog
import com.naoacrtoc.llamacpp.LlamaBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import android.content.Context
import android.os.Handler
import android.os.Looper
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.io.File

/**
 * 语音引擎自检（门禁 G-03-001 / G-03-002 / G-03-003）。
 *
 * 仅 Debug 构建通过 `MainActivity --ez selftest true` 触发。
 * 结果全部写 logcat，tag = `SpeechSelfTest`。
 *
 * 模型目录约定（由 tools/fetch-models.sh 推送到设备）：
 *   /sdcard/naoacrtoc/models/asr/zh
 *   /sdcard/naoacrtoc/models/tts/vits-aishell3
 *   /sdcard/naoacrtoc/models/tts/kokoro-multi-lang-v1_1
 */
object SpeechSelfTest {

    private const val TAG = "SpeechSelfTest"

    /** 闭环检验用语料：短句 / 长句 / 含数字，各覆盖一种 CTC 前端行为 */
    private val TEST_PHRASES = listOf(
        "今天天气很好",
        "小米的核心价值观是什么",
        "一加一等于二",
    )

    /** 应用专属外部目录根：无需任何运行时权限；必须用 getExternalFilesDir 拿，
     *  硬编码 /sdcard 路径在应用视角会被 FUSE 重定向而不可见（实测踩过）。 */
    /**
     * 模型根目录解析（ADR-013）。
     *
     * 顺序：外部私有目录 → 内部 filesDir。
     *  - 外部目录开发期由 `adb push` 投放，方便热更新
     *  - 内部目录由 [ModelInstaller] 首次启动时从 assets 解压，
     *    系统**不会**清理它，因此清缓存/清数据不会让应用失效
     *
     * 解析规则：外部目录里若已有对应内容就用外部的（便于调试覆盖），
     * 否则回落到内部目录。两边都没有时返回外部目录，由调用方报缺失。
     */
    fun root(ctx: Context): File {
        val external = ctx.getExternalFilesDir(null)?.let { File(it, "models") }
        val internal = ModelInstaller.internalRoot(ctx)
        // 判据必须是「**有模型子目录**」，而不是「目录非空」。
        // 实测缺陷：外部目录里只放了一个测试用的 inject/xxx.wav，
        // 目录非空判断就成立 → 解析到外部 → 但外部没有模型 →
        // 报 ModelMissingException，而内部目录里明明装好了全套模型。
        if (hasModels(external)) return external!!
        if (hasModels(internal)) return internal
        return external ?: internal
    }

    /** 该目录是否含可用的模型（至少 asr/ 或 llm/ 子目录） */
    private fun hasModels(dir: File?): Boolean {
        if (dir == null || !dir.isDirectory) return false
        return File(dir, "asr").isDirectory || File(dir, "llm").isDirectory ||
            File(dir, "tts").isDirectory
    }

    /** 自检前确保目录树存在（应用创建的目录属主正确，shell 才能推送进去） */
    fun ensureDirs(ctx: Context) {
        listOf(asrDir(ctx), vitsDir(ctx), kokoroDir(ctx),
               asrMultiDir(ctx), File(root(ctx), "inject"),
               File(vitsDir(ctx), "dict"), File(root(ctx), "llm")).forEach { it.mkdirs() }
    }

    fun asrDir(ctx: Context) = File(root(ctx), "asr/zh")
    fun asrMultiDir(ctx: Context) = File(root(ctx), "asr/multi")
    fun vitsDir(ctx: Context) = File(root(ctx), "tts/vits-aishell3")
    fun kokoroDir(ctx: Context) = File(root(ctx), "tts/kokoro-multi-lang-v1_1")

    suspend fun runAsr(ctx: Context) {
        // zh 档（必需档，G-03 门禁口径）+ multi 档（若在位，注音探测）。
        // inject/ 目录测试 wav 由投放方保证 16k/mono/16bit。
        probeAsrDir(ctx, asrDir(ctx), "zh")
        val multi = asrMultiDir(ctx)
        if (multi.resolve("encoder.int8.onnx").isFile) probeAsrDir(ctx, multi, "multi")
    }

    /**
     * 载入指定目录并做**注音探测**：root/inject/ 下的 wav 文件逐个送入引擎产出转写文本。
     * 这是真机识别质量的确定性闭环验证（无需人耳/麦克风）。
     */
    private suspend fun probeAsrDir(ctx: Context, dir: File, label: String) = withContext(Dispatchers.IO) {
        if (!dir.isDirectory) {
            AppLog.w(TAG, "ASR[$label] 跳过：目录不存在 $dir")
            return@withContext
        }
        val engine = SherpaAsrEngine()
        try {
            engine.load(dir)
            AppLog.i(TAG, "ASR[$label]-LOAD OK engine=${engine.engineId}")
            val inj = File(root(ctx), "inject")
            val wavs = inj.listFiles { f -> f.isFile && f.name.endsWith(".wav") }
                ?.sortedBy { it.name } ?: emptyList()
            for (f in wavs) {
                val pcm = shortsFromWav(f) ?: continue
                try {
                    engine.reset()
                    engine.accept(pcm)
                    val text = engine.finish()
                    AppLog.i(TAG, "ASR[$label]-TRANS ${f.name}(${pcm.size}样本) → 「$text」")
                } catch (e: Exception) {
                    AppLog.e(TAG, "ASR[$label]-TRANS ${f.name} FAIL: ${e::class.java.simpleName}: ${e.message}")
                }
            }
        } catch (e: Exception) {
            AppLog.e(TAG, "ASR[$label]-LOAD FAIL ${e::class.java.simpleName}: ${e.message}")
        } finally {
            engine.close()
        }
    }

    /** 极简 WAV 读取：RIFF 扫 data 块，16-bit mono → ShortArray（小端） */
    private fun shortsFromWav(f: File): ShortArray? {
        return try {
            val b = f.readBytes()
            if (b.size < 44 || b[0] != 'R'.code.toByte() || b[1] != 'I'.code.toByte()) {
                AppLog.w(TAG, "wav 不合法：${f.name}")
                return null
            }
            var off = 12
            var dataOff = -1
            var dataLen = 0
            while (off + 8 <= b.size) {
                val cid = String(b, off, 4, Charsets.US_ASCII)
                var len = 0L
                for (k in 1..4) len = len or ((b[off + 4 + k - 1].toLong() and 0xff) shl (8 * (k - 1)))
                if (cid == "data") {
                    dataOff = off + 8
                    dataLen = len.toInt().coerceAtMost(b.size - dataOff)
                    break
                }
                off += 8 + len.toInt() + (len.toInt() % 2)
            }
            if (dataOff <= 0) {
                AppLog.w(TAG, "wav 无 data 块：${f.name}")
                return null
            }
            val n = dataLen / 2
            if (n <= 0) return null
            val out = ShortArray(n)
            for (i in 0 until n) {
                val lo = b[dataOff + 2 * i].toInt() and 0xff
                val hi = b[dataOff + 2 * i + 1].toInt()
                out[i] = ((hi shl 8) or lo).toShort()
            }
            out
        } catch (e: Exception) {
            AppLog.w(TAG, "wav 读取失败 ${f.name}: ${e.message}")
            null
        }
    }

    suspend fun runTts(name: String, engine: com.naoacrtoc.core.speech.TtsEngine, dir: File) =
        withContext(Dispatchers.IO) {
            if (!dir.isDirectory) {
                AppLog.w(TAG, "$name 跳过：模型目录不存在 $dir")
                return@withContext
            }
            try {
                engine.load(dir)
                AppLog.i(TAG, "$name-LOAD OK engine=${engine.engineId}")
            } catch (e: Exception) {
                AppLog.e(TAG, "$name-LOAD FAIL ${e::class.java.simpleName}: ${e.message}")
                return@withContext
            }
            try {
                val zh = engine.synthesize("小米的核心价值观是什么？答案是真诚热爱！", null)
                AppLog.i(TAG, "$name-SYNTH-ZH 采样=${zh.size}")
                val en = engine.synthesize("Hello, I am your desktop pet.", null)
                AppLog.i(TAG, "$name-SYNTH-EN 采样=${en.size}")
                // 判据：非空且不是全零
                val ok = zh.isNotEmpty() && zh.any { it != 0.toShort() }
                AppLog.i(TAG, "$name-RESULT ${if (ok) "PASS" else "FAIL(全零或空)"}")
            } catch (e: Exception) {
                AppLog.e(TAG, "$name-SYNTH FAIL ${e::class.java.simpleName}: ${e.message}")
            } finally {
                engine.close()
            }
        }

    suspend fun runAll(ctx: Context) {
        ensureDirs(ctx)
        AppLog.i(TAG, "=== 自检开始 ROOT=${root(ctx)} ===")
        runAsr(ctx)
        runTts("VITS", SherpaVitsTtsEngine(), vitsDir(ctx))
        runTts("KOKORO", SherpaKokoroTtsEngine(), kokoroDir(ctx))
        runRoundTrip(ctx)
        runLlm(ctx)
        runMainThreadGuardInjection(ctx)
        AppLog.i(TAG, "=== 自检结束 ===")
    }

    /**
     * LLM 自检（G-01-001 / G-01-002 / G-01-004）。
     *
     * 必须在**非主线程**调用（ADR-002 / F-04）：`runAll` 本身已在 Dispatchers.IO 下。
     */
    private suspend fun runLlm(ctx: Context) = withContext(Dispatchers.IO) {
        // D-QTTS-r3：常量改由 ModelInstaller 单源（原硬编码 qwen2.5-0.5b 导致探针恒 SKIP；
        // 现役资产 = files/models/llm/LFM2.5-230M-Q4_0.gguf，生产 SAF 覆盖不受此探针影响）
        val gguf = File(root(ctx), "llm/" + ModelInstaller.LLM_GGUF)
        if (!gguf.isFile) {
            AppLog.w(TAG, "LLM 跳过：GGUF 不存在 $gguf")
            return@withContext
        }
        val bridge = LlamaBridge()
        val tokens = StringBuilder()
        try {
            bridge.loadModel(gguf.absolutePath, nCtx = 2048, nThreads = 2)
            AppLog.i(TAG, "LLM-LOAD OK nCtx=${bridge.contextSize()}")

            // ChatML 风格模板；探针只验 bridge 机制（加载/prefill/生成/重载），
            // 模板与现役常量（LFM2.5）不做严格匹配——见 D-QTTS-r3
            val prompt = buildString {
                append("<|im_start|>system\n你是一个简洁的桌面宠物助手。<|im_end|>\n")
                append("<|im_start|>user\n用一句话介绍你自己。<|im_end|>\n")
                append("<|im_start|>assistant\n")
            }
            val t0 = System.currentTimeMillis()
            val ok = bridge.prefill(prompt)
            AppLog.i(
                TAG,
                "LLM-PREFILL ${if (ok) "OK" else "FAIL err=${bridge.lastPrefillError}"} " +
                    "promptLen=${prompt.length} promptTokens=${bridge.tokenCount(prompt)}",
            )
            if (!ok) return@withContext

            val text = bridge.generate(maxTokens = 64, temperature = 0.7f) { piece ->
                tokens.append(piece)
            }
            val ms = System.currentTimeMillis() - t0
            val n = tokens.count { !it.isWhitespace() }
            AppLog.i(TAG, "LLM-GEN 字符=${text.length} token回调=$n 耗时=${ms}ms")
            AppLog.i(TAG, "LLM-GEN 预览=${text.take(60)}")

            // G-01-004：卸载后可重复加载
            bridge.unload()
            val again = bridge.loadModel(gguf.absolutePath, nCtx = 2048, nThreads = 2)
            AppLog.i(TAG, "LLM-RELOAD ${if (again.isSuccess) "OK" else "FAIL"}")

            val pass = text.isNotBlank() && tokens.isNotEmpty() && again.isSuccess
            AppLog.i(TAG, "LLM-RESULT ${if (pass) "PASS" else "FAIL"}")
        } catch (e: Throwable) {
            AppLog.e(TAG, "LLM FAIL ${e::class.java.simpleName}: ${e.message}")
        } finally {
            bridge.unload()
            bridge.releaseCallback()
        }
    }

    /**
     * 注入自检（G-01-003）：**故意**在主线程调用 JNI 门面，
     * 必须被 `offMainThread()` 断言拦下。
     *
     * 这类"守卫代码"如果只是写着而没人验证过，等于没有——
     * 将来有人为了"简化"删掉 require() 时不会有任何信号。
     */
    // 必须在 IO 线程调用：若本函数跑在主线程，CountDownLatch.await 会阻塞主线程，
    // 而被投递的任务也要主线程执行 → 必然死锁（实测踩过）。
    private suspend fun runMainThreadGuardInjection(ctx: Context) = withContext(Dispatchers.IO) {
        val bridge = LlamaBridge()
        val caught = arrayOfNulls<Throwable>(1)
        val latch = CountDownLatch(1)

        // 真正把调用投递到主线程执行——否则测的是别的 assert，得出假阳性
        Handler(Looper.getMainLooper()).post {
            try {
                bridge.prefill("should never reach native")
            } catch (t: Throwable) {
                caught[0] = t
            } finally {
                latch.countDown()
            }
        }

        val done = latch.await(20, TimeUnit.SECONDS)
        val t = caught[0]
        // 必须同时满足：①确实在主线程执行了 ②被守卫拦住 ③消息来自主线程守卫。
        // Kotlin 的 require() 抛 IllegalArgumentException，不是 IllegalStateException。
        val ok = done &&
            t is IllegalArgumentException &&
            (t.message?.contains("主线程") == true)
        AppLog.i(
            TAG,
            "MAINTHREAD-GUARD ${if (ok) "PASS" else "FAIL"} " +
                "已执行=$done 拦截类型=${t?.let { it::class.java.simpleName }} 消息=${t?.message}",
        )
    }

    /**
     * 闭环检验（G-03-001 的可执行形态）：
     * VITS 合成一段中文 → 重采样到 16k → 喂给 ASR → 看识别文本。
     * 这条链路一旦通过，说明「模型可用 + 采样率约定正确 + 中文前端正常」三者同时成立。
     */
    private suspend fun runRoundTrip(ctx: Context) = withContext(Dispatchers.IO) {
        val ttsDir = vitsDir(ctx)
        val asrD = asrDir(ctx)
        if (!ttsDir.isDirectory || !asrD.isDirectory) {
            AppLog.w(TAG, "ROUNDTRIP 跳过：模型目录不完整")
            return@withContext
        }
        val tts = SherpaVitsTtsEngine()
        val asr = SherpaAsrEngine()
        try {
            tts.load(ttsDir)
            asr.load(asrD)
            var allPass = true
            for (phrase in TEST_PHRASES) {
                val raw = tts.synthesize(phrase, null)               // 8kHz
                val padded = padSilence(raw, 8_000, 300)             // 前后各 300ms 静音
                val up = resample(padded, 8_000, 16_000)             // → 16kHz
                asr.accept(up)
                val text = asr.finish()
                val cer = cer(phrase, text)
                AppLog.i(
                    TAG,
                    "ROUNDTRIP 期望=[$phrase] 实际=[$text] CER=${"%.2f".format(cer)} 采样=${up.size}",
                )
                allPass = allPass && cer <= CER_THRESHOLD
            }
            AppLog.i(TAG, "ROUNDTRIP-RESULT ${if (allPass) "PASS" else "FAIL"}")
        } catch (e: Exception) {
            AppLog.e(TAG, "ROUNDTRIP FAIL ${e::class.java.simpleName}: ${e.message}")
        } finally {
            tts.close(); asr.close()
        }
    }

    /**
     * 字符错误率（Levenshtein 距离 / 参考长度）。
     *
     * 为什么不用「子串命中」当判据：小型 CTC 模型在 TTS 合成音频上会出同音字
     * （实测「小米」→「你的」「核心」→「科心」），但链路本身是通的。
     * 逐字精确匹配会把**模型能力边界**误判成**管道故障**。
     */
    private fun cer(ref: String, hyp: String): Float {
        val a = ref.filter { !it.isWhitespace() }.toList()
        val b = hyp.filter { !it.isWhitespace() }.toList()
        if (a.isEmpty()) return 0f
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

    /** 验收阈值：该 CTC 小模型在合成音频上的可接受上限 */
    private const val CER_THRESHOLD = 0.35f

    /** 前后补静音。CTC 模型对首尾静音敏感，能显著改善识别稳定性。 */
    private fun padSilence(input: ShortArray, sampleRate: Int, ms: Int): ShortArray {
        val n = sampleRate * ms / 1000
        return ShortArray(input.size + 2 * n).also { out ->
            input.copyInto(out, n)
        }
    }

    /** 线性重采样（自检够用；生产链路由 AudioTrack 按原生采样率处理，不经过这里） */
    private fun resample(input: ShortArray, from: Int, to: Int): ShortArray {
        if (from == to) return input
        val step = from.toDouble() / to          // 源采样步进（升采样时 <1）
        val outLen = (input.size * (to.toDouble() / from)).toInt()   // 升采样 → 变长
        val out = ShortArray(outLen)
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