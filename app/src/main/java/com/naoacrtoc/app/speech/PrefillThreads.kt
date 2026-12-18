package com.naoacrtoc.app.speech

import android.content.Context
import com.naoacrtoc.core.util.AppLog
import com.naoacrtoc.core.util.LogPrivacy
import com.naoacrtoc.llamacpp.LlamaBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * prefill 线程扩展性探针。
 *
 * 背景：prefill 实测 ~33 tok/s，对 0.5B 模型异常（正常应数百 tok/s），
 * 且对 prompt 长度**完全线性**——说明它退化成了逐 token decode。
 *
 * 本探针扫 n_threads，看 prefill 是否随线程数扩展：
 *  - 随线程扩展 → 是算力/线程问题，调 n_threads_batch 即可解决
 *  - 不随线程扩展 → 是**每 token 的固定开销**（怀疑是无谓的 logits 计算）
 *
 * 入口：`adb shell am start -n com.naoacrtoc.app/.MainActivity --ez prefillthreads true`
 */
object PrefillThreads {
    private const val TAG = "PrefillThreads"

    private const val PROMPT =
        "system\n你是一只桌面宠物小猫，说话简短自然，多用口语短句，" +
            "不要使用 markdown 或符号，每句不超过二十个字。\n" +
            "user\n你好，你叫什么名字\nassistant\n"

    suspend fun run(ctx: Context) = withContext(Dispatchers.IO) {
        val root = ModelPaths.root(ctx)
        val gguf = File(root, "llm/" + ModelInstaller.LLM_GGUF)
        if (!gguf.isFile) { AppLog.w(TAG, "跳过：模型缺失"); return@withContext }

        AppLog.i(TAG, "=== prefill 线程扩展性扫描 ===")
        var prev = 0.0
        for (threads in listOf(2, 4, 6, 8)) {
            val bridge = LlamaBridge()
            try {
                bridge.loadModel(gguf.absolutePath, nCtx = 2048, nThreads = threads)
                    .onFailure {
                        AppLog.e(TAG, "threads=$threads 加载失败: code=${LogPrivacy.errorCode(it)}")
                        return@onFailure
                    }
                bridge.prefill(PROMPT)                        // 预热一次
                val samples = mutableListOf<Long>()
                repeat(3) {
                    val t0 = System.currentTimeMillis()
                    bridge.prefill(PROMPT)
                    samples.add(System.currentTimeMillis() - t0)
                }
                val best = samples.min()
                val avg = samples.average()
                val scale = if (prev > 0) "加速比 vs 前档 ${"%.2f".format(prev / best)}" else "基准"
                AppLog.i(
                    TAG,
                    "threads=$threads prefill 最短 ${best}ms 均 ${"%.0f".format(avg)}ms $scale",
                )
                prev = best.toDouble()
            } catch (e: Throwable) {
                AppLog.e(TAG, "threads=$threads FAIL code=${LogPrivacy.errorCode(e)}")
            } finally {
                bridge.unload(); bridge.releaseCallback()
            }
        }
        AppLog.i(
            TAG,
            "判读：若 best 随 threads 明显下降 → 算力瓶颈；" +
                "若基本持平 → 每 token 固定开销（优先查 logits 是否只算最后一个）",
        )
    }
}