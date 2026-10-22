package com.naoacrtoc.app.speech

import android.content.Context
import com.naoacrtoc.core.pipeline.PetPromptBuilder
import com.naoacrtoc.core.util.AppLog
import com.naoacrtoc.llamacpp.LlamaBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * r7 控制点实测探针 v2（D-QTTS-r7 §4）：**方案 c —— user turn 头部约束**。
 *
 * 裁决链（2026-10-22 五→六）：方案 b（system 尾）换语稳态 prefill 606–656ms 超带
 * （04 §7 [221,479]）→ 不采纳、不签新带 → 批准方案 c 实测：约束放 user turn 头部
 * 前缀、system 段零改动。
 *
 * c 形态：`<|im_start|>user\n[语言指令：…]\n{userText}<|im_end|>` ——
 * marker 用括号协议与用户正文区分，system 段（persona+/no_think）完全不动，
 * 预期复用线回到 65+（user 段重算量与 unconstrained 的 turn 变化同量）。
 *
 * 实测集（裁决六-3）：
 *  - 组 I prefill 对照：L1 A 基线 cold / L2 c(zh) 切换轮 / L3 c(zh) 同语连轮 /
 *    L4 c(en) 换语稳态 / L5 c(zh) 回切轮 / L6 A 基线回切；
 *  - 组 II 约束有效性：zh 首部×3 + en 首部×3 + 混合×2（「Hi 你好」「你好 Hi」），
 *    每轮 prefill 后 generate 40 tok，记录输出首部与 marker 是否被复读/污染。
 *
 * 判读四问（回报口径）：① 是否回到 04 §7 带；② 约束被正确执行且未污染用户语义；
 * ③ KV 前缀复用保持（复用 tok 数/满命中）；④ 有无回归（R2 保留线不动、探针独立
 * bridge 不触生产链）。
 *
 * 入口：`--ez langprobe true`（仅 Debug；b 方案数据已归档 03 卡记录 1）
 */
object LangProbe {
    private const val TAG = "LangProbe"

    private const val C_ZH = "[语言指令：请全程使用中文回答。]"
    private const val C_EN = "[Instruction: Please reply in English only.]"

    suspend fun run(ctx: Context) = withContext(Dispatchers.IO) {
        val root = ModelPaths.root(ctx)
        val gguf = File(root, "llm/" + ModelInstaller.LLM_GGUF)
        if (!gguf.isFile) { AppLog.w(TAG, "跳过：模型缺失"); return@withContext }

        val builder = PetPromptBuilder(
            style = ModelInstaller.PROMPT_STYLE,
            noThink = ModelInstaller.NO_THINK,
        )

        // 方案 c：user turn 头部约束（system 段零改动；marker=括号协议 + 空行分隔）
        fun withTurn(base: String, constraint: String): String {
            val marker = "<|im_start|>user\n"
            val idx = base.indexOf(marker)
            check(idx > 0) { "qwen 模板缺 user 段" }
            val insertAt = idx + marker.length
            return base.substring(0, insertAt) + constraint + "\n" + base.substring(insertAt)
        }
        fun cPrompt(q: String, constraint: String): String =
            withTurn(builder.build(q, emptyList()), constraint)

        val bridge = LlamaBridge()
        try {
            bridge.loadModel(gguf.absolutePath, nCtx = 2048, nThreads = 4)
                .onFailure { AppLog.e(TAG, "加载失败: ${it.message}"); return@withContext }

            fun probePrefill(stage: String, p: String) {
                val tokens = bridge.tokenCount(p)
                val t0 = System.currentTimeMillis()
                val ok = bridge.prefill(p)
                AppLog.i(
                    TAG,
                    "$stage chars=${p.length} tokens=$tokens " +
                        "prefill=${System.currentTimeMillis() - t0}ms ok=$ok",
                )
            }

            AppLog.i(TAG, "=== r7 控制点实测 v2：方案 c（user turn 头部约束）===")
            // —— 组 I：prefill 对照（L1 冷基线 → c(zh) 三态 → 回切）——
            probePrefill("L1 A基线cold    ", builder.build("你好，你叫什么名字", emptyList()))
            val cZhQ1 = cPrompt("你好，你叫什么名字", C_ZH)
            probePrefill("L2 c(zh)切换轮  ", cZhQ1)
            probePrefill("L3 c(zh)同语连轮", cZhQ1)
            probePrefill("L4 c(en)换语稳态", cPrompt("你好，你叫什么名字", C_EN))
            probePrefill("L5 c(zh)回切轮  ", cZhQ1)
            probePrefill("L6 A基线回切    ", builder.build("你好，你叫什么名字", emptyList()))

            // —— 组 II：约束有效性（q 首部驱动约束选择 = 首部规则→约束链）——
            data class Case(val tag: String, val q: String, val c: String)
            val cases = listOf(
                Case("g1 zh ", "你好，你叫什么名字", C_ZH),
                Case("g2 zh ", "今天天气怎么样", C_ZH),
                Case("g3 zh ", "再讲一个笑话", C_ZH),
                Case("g4 en ", "Hello, who are you?", C_EN),
                Case("g5 en ", "What is one plus one?", C_EN),
                Case("g6 en ", "Good morning my friend", C_EN),
                Case("g7 mix", "Hi 你好", C_EN),
                Case("g8 mix", "你好 Hi", C_ZH),
            )
            for (c in cases) {
                val p = cPrompt(c.q, c.c)
                val tokens = bridge.tokenCount(p)
                val t0 = System.currentTimeMillis()
                val okPf = bridge.prefill(p)
                val pfMs = System.currentTimeMillis() - t0
                val g0 = System.currentTimeMillis()
                val sb = StringBuilder()
                bridge.generate(maxTokens = 40, temperature = 0.7f) { sb.append(it) }
                // Qwen3 思考块剥离（探针内简化版，r7 生产码以 ThinkStripper 为准）：
                // 输出首段常为 <think>…</think>，判读取 </think> 之后的正文
                val all = sb.toString()
                val endIdx = all.indexOf("</think>")
                val out = (if (endIdx >= 0) all.substring(endIdx + 8) else all).trim()
                AppLog.i(
                    TAG,
                    "${c.tag} q=[${c.q.take(12)}] tokens=$tokens prefill=${pfMs}ms okPf=$okPf " +
                        "genMs=${System.currentTimeMillis() - g0} think=${endIdx >= 0} " +
                        "out=[${out.take(36)}]",
                )
            }
            AppLog.i(
                TAG,
                "判读四问：①L2/L4/L5 prefill 是否 ≤479ms；②生成组 out 是否按约束语言且未复读 marker；" +
                    "③native「复用前缀」是否保持（对照 prefill OK 行）；④有无 err/序错回归" +
                    "（对照复用前缀/完全命中日志行）",
            )
        } catch (e: Throwable) {
            AppLog.e(TAG, "FAIL ${e::class.java.simpleName}: ${e.message}")
        } finally {
            bridge.unload(); bridge.releaseCallback()
        }
    }
}
