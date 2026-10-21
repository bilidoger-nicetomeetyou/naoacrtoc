package com.naoacrtoc.app.llm

import android.content.Context
import android.os.Debug
import android.util.Log
import com.naoacrtoc.llamacpp.LlamaBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * LLM 候选基准探针（仅 Debug，`--ez llmbench true`）。R-LLM-01。
 *
 * 背景：用户反馈替换前的旧一代模型体验差（回复空洞、极短输入退化；
 * 前代退役史与现役选型见 framework/docs/PROJECT-000/07-llm-model-selection.md，D-QTTS-r5）。
 * 本探针在**同一真机、同一 llama.cpp、同一人格 system prompt**下顺序
 * 加载候选 GGUF，量化并输出 raw 文本供人工评审：
 *   - 加载耗时 / native 内存增量
 *   - 每问 prefill 耗时（含 KV 前缀复用 —— 与生产每轮全量 prefill 同构）
 *   - 首 token 延迟、生成字符/s（按 prompt tokenCounts 归一）
 *   - 输出文本（人格遵守、中文自然度、长度控制、极短输入是否退化）
 *
 * 候选文件用 adb push 到 files/llmbench 目录（不经 ModelInstaller），
 *   Qwen3* → qwen3（assistant 段后直接注入空 think 闭合块，等价 enable_thinking=false，
 *                  否则 128 token 预算全被思考吃掉）
 *   LFM2*  → lfm2（Liquid 官方 llama.cpp 示例格式，<|startoftext|> 起）
 *   Llama* → llama3（start_header_id 格式）
 *   其余   → chatml（族外兜底）
 *
 * 运行契约：
 *   - 全程 Dispatchers.IO（LlamaBridge 禁主线程，ADR-002/F-04）；
 *   - 每个候选先 unload 再装下一个，避免多 llama_context 同时驻留；
 *   - 与生产同构：每问 buildPrompt→prefill(全量)→generate（KV 随轮次按前缀复用）。
 */
object LlmBench {
    private const val TAG = "LlmBench"
    private const val N_CTX = 2048
    private const val N_THREADS = 4
    private const val MAX_TOKENS = 96
    private const val TEMP = 0.7f

    /** 与生产 PetPromptBuilder.DEFAULT_PERSONA 一致（换模型保持公平）；qwen3 需再挂 /no_think */
    private const val PERSONA =
        "你是一只桌面宠物小猫，说话简短自然，多用口语短句，" +
            "不要使用 markdown 或符号，每句不超过二十个字。" +
            "无论用户说什么，你都必须用一两句中文回应，绝对不要沉默。"

    /** Q6 是极短输入：历史实测 0.5B 在此「首采样即 EOS」退化 */
    private val QUESTIONS = listOf(
        "你好，你叫什么名字？",
        "我有点不开心。",
        "给我讲个简短的小笑话。",
        "香蕉和苹果哪个更甜？",
        "我们一起玩什么好玩的？",
        "这是什么？",
    )

    suspend fun run(ctx: Context) = withContext(Dispatchers.IO) {
        val dir = File(ctx.filesDir, "llmbench")
        val files = dir.listFiles { f -> f.extension == "gguf" }?.sortedBy { it.name }
            ?: emptyList()
        if (files.isEmpty()) {
            Log.e(TAG, "bench 目录无候选 GGUF：$dir")
            return@withContext
        }
        Log.i(TAG, "=== LLM BENCH 开始 候选=${files.size} 初始native=${nativeMem()}MB ===")
        for (f in files) {
            benchOne(f)
        }
        Log.i(TAG, "=== LLM BENCH 结束 ===")
    }

    private fun benchOne(gguf: File) {
        val template = when {
            gguf.name.startsWith("Qwen3") -> "qwen3"
            gguf.name.startsWith("LFM2") -> "lfm2"
            gguf.name.startsWith("Llama") -> "llama3"
            gguf.name.startsWith("gemma") -> "gemma4"
            else -> "chatml"
        }
        Log.i(TAG, "--- ${gguf.name} ${gguf.length() / 1048576}MB template=$template ---")
        val bridge = LlamaBridge()
        try {
            val t0 = System.currentTimeMillis()
            if (bridge.loadModel(gguf.absolutePath, N_CTX, N_THREADS,
                    gguf.name.startsWith("LFM2")).isFailure) {
                Log.i(TAG, "[FAIL] 加载失败: ${bridge.lastPrefillError}")
                return
            }
            val loadMs = System.currentTimeMillis() - t0
            Log.i(TAG, "加载 ${loadMs}ms native=${nativeMem()}MB")

            var prefillSum = 0L
            var firstTokSum = 0L
            var genChars = 0
            var genMsSum = 0L
            var emptyRuns = 0
            for (q in QUESTIONS) {
                val prompt = buildPrompt(q, template)
                val ptoks = bridge.tokenCount(prompt)

                val pf0 = System.currentTimeMillis()
                val pfOk = bridge.prefill(prompt)
                val pfMs = System.currentTimeMillis() - pf0
                if (!pfOk) {
                    Log.i(TAG, "[FAIL] prefill err=${bridge.lastPrefillError} Q=$q")
                    return
                }

                val firstTokBox = longArrayOf(-1L)
                val gen0 = System.currentTimeMillis()
                val out = bridge.generate(
                    maxTokens = MAX_TOKENS,
                    temperature = TEMP,
                    onToken = { piece ->
                        if (firstTokBox[0] < 0) firstTokBox[0] = System.currentTimeMillis() - gen0
                    },
                )
                val genMs = System.currentTimeMillis() - gen0
                if (out.isBlank()) emptyRuns++
                Log.i(
                    TAG,
                    "[Q] $q ->「${out.replace("\n", "\\n")}」 " +
                        "pf=${pfMs}ms(ptok=$ptoks) 首tok=${firstTokBox[0]}ms gen=${genMs}ms 字符=${out.length}",
                )
                prefillSum += pfMs
                if (firstTokBox[0] >= 0) firstTokSum += firstTokBox[0]
                genChars += out.length
                genMsSum += genMs
            }

            val cps = if (genMsSum > 0) genChars * 1000.0 / genMsSum else 0.0
            Log.i(
                TAG,
                "[SUM] ${gguf.name} 载=${loadMs}ms meanpf=${prefillSum / QUESTIONS.size}ms " +
                    "mean首tok=${firstTokSum / QUESTIONS.size}ms 空跑=$emptyRuns " +
                    "速度=${"%.1f".format(cps)}字符/s 均gen=${genMsSum / QUESTIONS.size}ms",
            )
        } catch (e: Throwable) {
            Log.e(TAG, "[FAIL] ${gguf.name}: ${e::class.java.simpleName}: ${e.message}")
        } finally {
            runCatching { bridge.unload() }
            runCatching { bridge.releaseCallback() }
        }
    }

    private fun nativeMem(): Long = Debug.getNativeHeapAllocatedSize() / 1048576

    /** 生产同构 chat prompt：system + 单轮 user（无历史） */
    private fun buildPrompt(userText: String, template: String): String = when (template) {
        // Qwen3：官方软开关 /no_think 挂 system 尾（空闭合块注入已被实测证伪：
        // think 照跑，96 token 预算被思考吃穿）。直接答，等价 enable_thinking=false。
        "qwen3" -> imChain(userText, assistantSuffix = "", sysExtra = " /no_think")
        "lfm2" -> imChain(userText)  // add_special=true 自注 BOS；再带 <|startoftext|> 字面量会双 BOS（实证警告）
        "llama3" -> (
            "<|begin_of_text|><|start_header_id|>system<|end_header_id|>\n\n" +
                PERSONA + "<|eot_id|><|start_header_id|>user<|end_header_id|>\n\n" +
                userText + "<|eot_id|><|start_header_id|>assistant<|end_header_id|>\n\n"
            )
        "gemma4" -> (
            // Gemma4 canonical（chat_template.jinja）：bos + <|turn>…<turn|> 轮界；
            // enable_thinking 默认 false，无需软开关（与 Qwen3 相反）。
            "<bos><|turn>system\n" + PERSONA + "<turn|>\n" +
                "<|turn>user\n" + userText + "<turn|>\n" +
                "<|turn>model\n"
            )
        else -> imChain(userText)  // chatml（族外兜底）
    }

    private fun imChain(userText: String, assistantSuffix: String = "", sysExtra: String = ""): String =
        "<|im_start|>system\n" + PERSONA + sysExtra + "<|im_end|>\n" +
            "<|im_start|>user\n" + userText + "<|im_end|>\n" +
            "<|im_start|>assistant\n" + assistantSuffix
}
