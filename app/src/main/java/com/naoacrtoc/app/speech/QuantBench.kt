package com.naoacrtoc.app.speech

import android.content.Context
import com.naoacrtoc.core.util.AppLog
import com.naoacrtoc.llamacpp.LlamaBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 量化格式横向对比（KleidiAI 是否真能加速）。
 *
 * 背景：加载日志显示
 *   `tensor 'token_embd.weight' (q5_0) ... cannot be used with preferred
 *    buffer type CPU_KLEIDIAI, using CPU instead`
 * 即当前 Q4_K_M 权重（q5_0/q4_K/q6_K）**KleidiAI 一个都不支持**，
 * 加速完全空转。而 Q4_0 是 KleidiAI 唯一支持的量化格式。
 *
 * Q4_0 还比 Q4_K_M 更小（409MB vs 469MB）。若速度相当，就是双赢。
 *
 * 本探针对两个模型测：prefill（批处理）+ generate（逐 token）。
 * 入口：`--ez quantbench true`
 */
object QuantBench {
    private const val TAG = "QuantBench"

    private const val PROMPT =
        "system\n你是一只桌面宠物小猫，说话简短自然，多用口语短句，" +
            "不要使用 markdown 或符号，每句不超过二十个字。\n" +
            "user\n你好，你叫什么名字\nassistant\n"

    suspend fun run(ctx: Context) = withContext(Dispatchers.IO) {
        val root = SpeechSelfTest.root(ctx)
        val llmDir = File(root, "llm")

        for (name in listOf("qwen2.5-0.5b-instruct-q4_k_m.gguf", "qwen2.5-0.5b-instruct-q4_0.gguf")) {
            val f = File(llmDir, name)
            if (!f.isFile) { AppLog.w(TAG, "跳过 $name（未推送）"); continue }
            val bridge = LlamaBridge()
            try {
                AppLog.i(TAG, "=== $name (${f.length() / 1048576}MB) ===")
                bridge.loadModel(f.absolutePath, nCtx = 2048, nThreads = 4)
                    .onFailure {
                        AppLog.e(TAG, "$name 加载失败: ${it.message}")
                        return@onFailure
                    }

                bridge.prefill(PROMPT)   // 预热
                val pf = mutableListOf<Long>()
                repeat(3) {
                    val t0 = System.currentTimeMillis()
                    bridge.prefill(PROMPT)
                    pf.add(System.currentTimeMillis() - t0)
                }

                val out = StringBuilder()
                var firstTokenMs = 0L
                var n = 0
                val g0 = System.currentTimeMillis()
                bridge.generate(maxTokens = 64, temperature = 0.7f) { piece ->
                    if (n == 0) firstTokenMs = System.currentTimeMillis() - g0
                    n++
                    out.append(piece)
                }
                val genMs = System.currentTimeMillis() - g0
                val tps = if (genMs > 0) n * 1000.0 / genMs else 0.0

                AppLog.i(
                    TAG,
                    "$name prefill ${pf.min()}ms | generate ${n}tok/${genMs}ms = ${"%.1f".format(tps)} tok/s | 首token ${firstTokenMs}ms",
                )
                AppLog.i(TAG, "   输出样本: [${out.toString().take(40)}]")
            } catch (e: Throwable) {
                AppLog.e(TAG, "$name FAIL ${e::class.java.simpleName}: ${e.message}")
            } finally {
                bridge.unload(); bridge.releaseCallback()
            }
        }
        AppLog.i(TAG, "判读：Q4_0 若 prefill 明显更快 → KleidiAI 生效且值得换默认量化格式")
    }
}