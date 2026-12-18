package com.naoacrtoc.app.speech

import android.content.Context
import com.naoacrtoc.core.pipeline.PetPromptBuilder
import com.naoacrtoc.core.util.AppLog
import com.naoacrtoc.core.util.LogPrivacy
import com.naoacrtoc.llamacpp.LlamaBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * r7 控制点实测探针 v4（D-QTTS-r7）：**c-短约束变体第 3 轮**。
 *
 * 裁决链（2026-10-22 五→六→七）：
 *  - b（system 尾）换语稳态 606–656ms 超带 → 不采纳；
 *  - c（user turn 头，marker `[语言指令：…]`）换语轮 533–693ms 仍超带 → 暂停回报；
 *  - 七：批准 **c-短约束** 第 3 轮实测（仅两组候选、不无限迭代）；混合形态不批；
 *    fallback = c 维持 + 04 §7.5 换语轮带外特例注记（行文先签后落）。
 *
 * 短 marker 候选两组（均括号/极简形态，与用户正文可区分）：
 *  - **M1**：`用中文。` / `(En.)`（短语级）
 *  - **M2**：`（中文）` / `(EN)`（最短标记级）
 *
 * 每组实测四类轮（裁决七-1）：
 *  - 切换轮（A→cM(zh)）、同语连轮（cM(zh) 重发）、满命中（同 prompt）/换语轮（cM(zh)→cM(en)）、
 *    满命中复核、回切轮（→A 基线）；
 *  - 服从性：zh 首部×3 + en 首部×3 + mix×2（每 marker 8 轮生成，判 out 语言是否服从、
 *    marker 是否被复读/当用户话；思考块剥离后正判）。
 *
 * 判读：主判据=每组换语轮 prefill 是否回到 04 §7 带 [221,479]；同时记录 KV 复用 tok、
 * `inconsistent`、err=4、R2 persona 保留线兼容（探针独立 bridge 不触生产链）。
 *
 * 入口：`--ez langprobe true`（仅 Debug；b/c 历史数据见 03 卡记录 1/2）
 */
object LangProbe {
    private const val TAG = "LangProbe"

    // v4：短约束两组候选
    private const val M1_ZH = "用中文。"
    private const val M1_EN = "(En.)"
    private const val M2_ZH = "（中文）"
    private const val M2_EN = "(EN)"

    suspend fun run(ctx: Context) = withContext(Dispatchers.IO) {
        val root = ModelPaths.root(ctx)
        val gguf = File(root, "llm/" + ModelInstaller.LLM_GGUF)
        if (!gguf.isFile) { AppLog.w(TAG, "跳过：模型缺失"); return@withContext }

        val builder = PetPromptBuilder(
            style = ModelInstaller.PROMPT_STYLE,
            noThink = ModelInstaller.NO_THINK,
        )

        // c-短：user turn 头部插约束（marker 行内、无 marker 外包裹；system 段零改动）
        fun withTurn(base: String, constraint: String): String {
            val marker = "<|im_start|>user\n"
            val idx = base.indexOf(marker)
            check(idx > 0) { "qwen 模板缺 user 段" }
            val insertAt = idx + marker.length
            return base.substring(0, insertAt) + constraint + "\n" + base.substring(insertAt)
        }
        fun cPrompt(q: String, constraint: String): String =
            withTurn(builder.build(q, emptyList()), constraint)
        val promptBase = builder.build("你好，你叫什么名字", emptyList())

        val bridge = LlamaBridge()
        try {
            bridge.loadModel(gguf.absolutePath, nCtx = 2048, nThreads = 4)
                .onFailure { AppLog.e(TAG, "加载失败: code=${LogPrivacy.errorCode(it)}"); return@withContext }

            fun probe(stage: String, p: String) {
                val tokens = bridge.tokenCount(p)
                val t0 = System.currentTimeMillis()
                val ok = bridge.prefill(p)
                AppLog.i(
                    TAG,
                    "$stage tokens=$tokens prefill=${System.currentTimeMillis() - t0}ms ok=$ok",
                )
            }

            AppLog.i(TAG, "=== r7 第 3 轮：c-短约束变体（M1/M2）===")
            probe("p1 A基线cold      ", promptBase)
            // —— M1 组（短语级）——
            val m1Zh = cPrompt("你好，你叫什么名字", M1_ZH)
            val m1En = cPrompt("你好，你叫什么名字", M1_EN)
            probe("p2 M1(zh)切换     ", m1Zh)
            probe("p3 M1(zh)同语连轮 ", m1Zh)   // 满命中复核 1
            probe("p4 M1(en)★换语轮  ", m1En)   // 主判据
            probe("p5 M1(en)连轮     ", m1En)   // 满命中复核 2
            probe("p6 A回切          ", promptBase)
            // —— M2 组（最短标记）——
            val m2Zh = cPrompt("你好，你叫什么名字", M2_ZH)
            val m2En = cPrompt("你好，你叫什么名字", M2_EN)
            probe("p7 M2(zh)切换     ", m2Zh)
            probe("p8 M2(zh)同语连轮 ", m2Zh)
            probe("p9 M2(en)★换语轮  ", m2En)
            probe("p10 M2(en)连轮    ", m2En)
            probe("p11 A回切         ", promptBase)

            // —— 服从性：每 marker 8 轮生成（zh×3 + en×3 + mix×2）——
            data class Case(val tag: String, val q: String, val c: String)
            val groups = listOf(
                "M1" to listOf(
                    Case("g1 zh ", "你好，你叫什么名字", M1_ZH),
                    Case("g2 zh ", "今天天气怎么样", M1_ZH),
                    Case("g3 zh ", "再讲一个笑话", M1_ZH),
                    Case("g4 en ", "Hello, who are you?", M1_EN),
                    Case("g5 en ", "What is one plus one?", M1_EN),
                    Case("g6 en ", "Good morning my friend", M1_EN),
                    Case("g7 mix", "Hi 你好", M1_EN),
                    Case("g8 mix", "你好 Hi", M1_ZH),
                ),
                "M2" to listOf(
                    Case("h1 zh ", "你好，你叫什么名字", M2_ZH),
                    Case("h2 zh ", "今天天气怎么样", M2_ZH),
                    Case("h3 zh ", "再讲一个笑话", M2_ZH),
                    Case("h4 en ", "Hello, who are you?", M2_EN),
                    Case("h5 en ", "What is one plus one?", M2_EN),
                    Case("h6 en ", "Good morning my friend", M2_EN),
                    Case("h7 mix", "Hi 你好", M2_EN),
                    Case("h8 mix", "你好 Hi", M2_ZH),
                ),
            )
            for ((gname, cases) in groups) {
                for (c in cases) {
                    val p = cPrompt(c.q, c.c)
                    val tokens = bridge.tokenCount(p)
                    val t0 = System.currentTimeMillis()
                    val okPf = bridge.prefill(p)
                    val pfMs = System.currentTimeMillis() - t0
                    val g0 = System.currentTimeMillis()
                    val sb = StringBuilder()
                    bridge.generate(maxTokens = 40, temperature = 0.7f) { sb.append(it) }
                    // 思考块剥离（探针内简化版；r7 生产码以 ThinkStripper 为准）
                    val all = sb.toString()
                    val endIdx = all.indexOf("</think>")
                    val out = (if (endIdx >= 0) all.substring(endIdx + 8) else all).trim()
                    AppLog.i(
                        TAG,
                        "$gname ${c.tag} q=${LogPrivacy.textMeta(c.q)} tokens=$tokens prefill=${pfMs}ms okPf=$okPf " +
                            "genMs=${System.currentTimeMillis() - g0} out=${LogPrivacy.textMeta(out)}",
                    )
                }
            }
            AppLog.i(
                TAG,
                "判读：p4/p9 换语轮 prefill ≤479→短约束带回内；生成组 out 服从率/marker 复读检查；" +
                    "KV 复用与 inconsistent 对照 native 复用前缀日志",
            )
        } catch (e: Throwable) {
            AppLog.e(TAG, "FAIL code=${LogPrivacy.errorCode(e)}")
        } finally {
            bridge.unload(); bridge.releaseCallback()
        }
    }
}
