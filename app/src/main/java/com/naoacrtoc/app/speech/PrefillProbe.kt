package com.naoacrtoc.app.speech

import android.content.Context
import com.naoacrtoc.app.llm.LlamaLlmPort
import com.naoacrtoc.core.pipeline.PetPromptBuilder
import com.naoacrtoc.core.pipeline.Turn
import com.naoacrtoc.core.util.AppLog
import com.naoacrtoc.core.util.LogPrivacy
import com.naoacrtoc.llamacpp.LlamaBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * prefill 性能探针。
 *
 * 动机：端到端实测发现 `prefill 3056ms` 而 `生成 1101ms` —— **prefill 比生成还慢**。
 * 一个 ~80 token 的 prompt 用 3 秒，按 26 tok/s 算。这对 0.5B 模型是异常的
 * （批处理 prefill 正常应在数百 tok/s），意味着有 2 秒以上的可回收延迟。
 *
 * 关键分辨实验：连续跑 N 次 prefill。
 *  - 若第 2 次起大幅变快 → 是**冷启动**（页错误 / 权重预热 / 线程池起旋），
 *    可以在模型加载后做一次 dummy prefill 预热。
 *  - 若每次都慢 → 是**批处理失效**，要查 n_ubatch / n_batch / 线程数。
 *
 * 入口：`adb shell am start -n com.naoacrtoc.app/.MainActivity --ez prefillprobe true`
 */
object PrefillProbe {
    private const val TAG = "PrefillProbe"

    private const val SHORT = "user\n你好\nassistant\n"
    private const val REAL =
        "system\n你是一只桌面宠物小猫，说话简短自然，多用口语短句，" +
            "不要使用 markdown 或符号，每句不超过二十个字。\n" +
            "user\n你好，你叫什么名字\nassistant\n"
    /** 人工放大版：把 prompt 复制 N 份，看耗时是否线性 —— 线性=批处理在工作。
     *  N=5（1+5×44=221 tok）：须 ≤ 生产 n_batch=256——放 8（353 tok）会撞 vendored
     *  GGML_ASSERT(n_tokens_all <= n_batch) 直接 SIGABRT（新发现 A 真根因，r6 审计钉）。 */
    private const val REPEAT = 5

    suspend fun run(ctx: Context) = withContext(Dispatchers.IO) {
        val root = ModelPaths.root(ctx)
        val gguf = File(root, "llm/" + ModelInstaller.LLM_GGUF)
        if (!gguf.isFile) { AppLog.w(TAG, "跳过：模型缺失"); return@withContext }

        val bridge = LlamaBridge()
        try {
            AppLog.i(TAG, "加载模型 threads=4 ...")
            bridge.loadModel(gguf.absolutePath, nCtx = 2048, nThreads = 4)
                .onFailure { AppLog.e(TAG, "加载失败: code=${LogPrivacy.errorCode(it)}"); return@withContext }

            // --- 1) 连续 prefill：分辨冷启动 vs 稳态 ---
            AppLog.i(TAG, "=== 连续 prefill ×4（真实 prompt）===")
            repeat(4) { i ->
                val t0 = System.currentTimeMillis()
                val ok = bridge.prefill(REAL)
                val ms = System.currentTimeMillis() - t0
                AppLog.i(TAG, "第${i + 1}次: ${ms}ms ok=$ok  (${if (ms > 0) "" else "-"})")
            }

            // --- 2) 极短 prompt：只有 BOS+几个 token，用于测固定开销 ---
            AppLog.i(TAG, "=== 极短 prompt ×2（固定开销基线）===")
            repeat(2) { i ->
                val t0 = System.currentTimeMillis()
                bridge.prefill(SHORT)
                AppLog.i(TAG, "短第${i + 1}次: ${System.currentTimeMillis() - t0}ms")
            }

            // --- 3) 放大 prompt：8 份重复，看是否线性 ---
            AppLog.i(TAG, "=== 放大 prompt ×2（${REPEAT}份，测批处理线性度）===")
            val big = buildString { repeat(REPEAT) { append(REAL) } }
            repeat(2) { i ->
                val t0 = System.currentTimeMillis()
                bridge.prefill(big)
                val ms = System.currentTimeMillis() - t0
                AppLog.i(TAG, "大第${i + 1}次: ${ms}ms （短基线 ${""}）")
            }

            // --- 4) KV 复用：prefill 一次后增量追加，看追加是否更快 ---
            AppLog.i(TAG, "=== 结论参考：若第2次起快 → 冷启动，dummy prefill 即可预热 ===")
        } catch (e: Throwable) {
            AppLog.e(TAG, "FAIL code=${LogPrivacy.errorCode(e)}")
        } finally {
            bridge.unload(); bridge.releaseCallback()
        }
    }

    @Suppress("unused")
    private fun unusedPromptHint() = PetPromptBuilder().build("x", emptyList<Turn>())
}