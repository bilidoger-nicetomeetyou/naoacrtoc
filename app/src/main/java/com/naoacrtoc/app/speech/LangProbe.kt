package com.naoacrtoc.app.speech

import android.content.Context
import com.naoacrtoc.core.pipeline.PetPromptBuilder
import com.naoacrtoc.core.util.AppLog
import com.naoacrtoc.llamacpp.LlamaBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * r7 控制点实测探针（D-QTTS-r7 §4）：语言约束落点对 prefill 与 KV 前缀复用的代价。
 *
 * 实测口径（裁决 2026-10-22 四二：控制点先实测再定稿）：
 *  - P1/P2：现状基线（A 形态 = persona+`/no_think`+turn，无语言约束）——cold 值与
 *    完全命中复用值对照；
 *  - P3/P4：**方案 b**（system 尾部约束 zh）——切换轮的 prefill 代价与复用长度；
 *  - P5：换语稳态（zh→en 双语轮换）——生产 per-turn 切换的稳态形态；
 *  - P6：回到 A 基线（验证复用线回切也保持 persona 段）。
 *
 * 约束注入模拟与 r7 落码等位：在 qwen 模板**首个 `<|im_end|>`（system 段尾）之前**
 * 插约束，即 `persona + " /no_think" + 语言指令`（卡 §6「/no_think 尾附」共存位）。
 * Cand 约束文本：zh=` 请全程使用中文回答。`、en=` Reply in English only.`（实测其 token 数）。
 *
 * 判读（数据写入日志供回报）：
 *  - P3/P5 稳态 prefill ≤ 04 §7 带（221–479ms）且 native「复用前缀」≈ persona 段（65 附近）
 *    → 方案 b 可采纳；
 *  - reuse=0（前缀复用破坏）或 prefill 超带 → **暂停回报**，转 user turn 头部约束或等价方案。
 *
 * 入口：`--ez langprobe true`（仅 Debug；不触 KvProbe/PetLoop 既有采样与 KV 逻辑）
 */
object LangProbe {
    private const val TAG = "LangProbe"

    suspend fun run(ctx: Context) = withContext(Dispatchers.IO) {
        val root = ModelPaths.root(ctx)
        val gguf = File(root, "llm/" + ModelInstaller.LLM_GGUF)
        if (!gguf.isFile) { AppLog.w(TAG, "跳过：模型缺失"); return@withContext }

        // 与生产同款 builder（ConversationEngine L121：style/noThink 同源）
        val builder = PetPromptBuilder(
            style = ModelInstaller.PROMPT_STYLE,
            noThink = ModelInstaller.NO_THINK,
        )
        val promptBase = builder.build("你好，你叫什么名字", emptyList())

        // 方案 b 模拟：system 段尾（首个 <|im_end|> 前）插约束 —— qwen 模板内
        // systemBody() 之后、<|im_end|> 之前，与 r7 落码的 PetPromptBuilder 插桩等位
        fun withLang(base: String, constraint: String): String {
            val idx = base.indexOf("<|im_end|>")
            check(idx > 0) { "qwen 模板缺 <|im_end|>" }
            return base.substring(0, idx) + constraint + base.substring(idx)
        }
        val promptZh = withLang(promptBase, " 请全程使用中文回答。")
        val promptEn = withLang(promptBase, " Reply in English only.")

        val bridge = LlamaBridge()
        try {
            bridge.loadModel(gguf.absolutePath, nCtx = 2048, nThreads = 4)
                .onFailure { AppLog.e(TAG, "加载失败: ${it.message}"); return@withContext }

            fun probe(stage: String, p: String) {
                val tokens = bridge.tokenCount(p)
                val t0 = System.currentTimeMillis()
                val ok = bridge.prefill(p)
                AppLog.i(
                    TAG,
                    "$stage chars=${p.length} tokens=$tokens " +
                        "prefill=${System.currentTimeMillis() - t0}ms ok=$ok",
                )
            }

            AppLog.i(TAG, "=== r7 控制点实测：方案 b（system 尾部约束）===")
            probe("P1 A基线cold     ", promptBase) // cold 全量
            probe("P2 A基线复用     ", promptBase) // 完全命中（R1 防线）
            probe("P3 b(zh)切换轮   ", promptZh)   // vs cached(76)：persona 段复用
            probe("P4 b(zh)复用     ", promptZh)   // 完全命中
            probe("P5 b(en)换语稳态 ", promptEn)   // 生产 per-turn 换语稳态
            probe("P6 A基线回切     ", promptBase) // 回切复用验证
            AppLog.i(
                TAG,
                "判读：P3/P5 prefill 稳态 ≤479ms 且「复用前缀」≈65（persona 段保持）→ 方案 b 可采纳；" +
                    "reuse=0 或超带 → 暂停回报（对照 native 复用前缀日志行）",
            )
        } catch (e: Throwable) {
            AppLog.e(TAG, "FAIL ${e::class.java.simpleName}: ${e.message}")
        } finally {
            bridge.unload(); bridge.releaseCallback()
        }
    }
}
