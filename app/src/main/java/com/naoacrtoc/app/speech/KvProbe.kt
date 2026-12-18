package com.naoacrtoc.app.speech

import android.content.Context
import com.naoacrtoc.core.pipeline.PetPromptBuilder
import com.naoacrtoc.core.pipeline.Turn
import com.naoacrtoc.core.util.AppLog
import com.naoacrtoc.core.util.LogPrivacy
import com.naoacrtoc.llamacpp.LlamaBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 多轮对话 prefill 探针（验证 KV 前缀缓存复用）。
 *
 * 场景：真实对话里 system prompt（人格）是**恒定**的，
 * 每轮只有末尾的 user/assistant 段变化。传统 prefill 每轮都全量重算，
 * 实测 ~1100ms，其中绝大部分是在重复算同样的前缀。
 *
 * 本探针连做 4 轮相同 system prompt、只有 user 段变化的 prefill，
 * 看第 2 轮起是否显著变快，并校验输出内容仍然正确（缓存错了会串味）。
 *
 * 入口：`--ez kvprobe true`
 */
object KvProbe {
    private const val TAG = "KvProbe"

    suspend fun run(ctx: Context) = withContext(Dispatchers.IO) {
        val root = ModelPaths.root(ctx)
        val gguf = File(root, "llm/" + ModelInstaller.LLM_GGUF)
        if (!gguf.isFile) { AppLog.w(TAG, "跳过：模型缺失"); return@withContext }

        val builder = PetPromptBuilder()
        val history = ArrayDeque<Turn>()
        val questions = listOf(
            "你好，你叫什么名字",
            "你会做什么",
            "今天天气怎么样",
            "再见",
        )

        val bridge = LlamaBridge()
        try {
            bridge.loadModel(gguf.absolutePath, nCtx = 2048, nThreads = 4)
                .onFailure { AppLog.e(TAG, "加载失败: code=${LogPrivacy.errorCode(it)}"); return@withContext }

            AppLog.i(TAG, "=== 连续 4 轮 prefill（system prompt 恒定）===")
            questions.forEachIndexed { i, q ->
                val prompt = builder.build(q, history.toList())
                val t0 = System.currentTimeMillis()
                val ok = bridge.prefill(prompt)
                val pfMs = System.currentTimeMillis() - t0

                val g0 = System.currentTimeMillis()
                val sb = StringBuilder()
                bridge.generate(maxTokens = 40, temperature = 0.7f) { sb.append(it) }
                val genMs = System.currentTimeMillis() - g0

                AppLog.i(
                    TAG,
                    "第${i + 1}轮 问=${LogPrivacy.textMeta(q)} prefill ${pfMs}ms 生成 ${genMs}ms ok=$ok",
                )
                AppLog.i(TAG, "   答=${LogPrivacy.textMeta(sb.toString())}")

                // 累积历史，模拟真实多轮
                history.addLast(Turn(Turn.Role.USER, q))
                history.addLast(Turn(Turn.Role.ASSISTANT, sb.toString()))
            }
            AppLog.i(
                TAG,
                "判读：第 2 轮起 prefill 若显著快于第 1 轮 → 前缀缓存生效；" +
                    "若答案开始重复/串味 → 缓存复用有 bug，必须回退",
            )
        } catch (e: Throwable) {
            AppLog.e(TAG, "FAIL code=${LogPrivacy.errorCode(e)}")
        } finally {
            bridge.unload(); bridge.releaseCallback()
        }
    }
}