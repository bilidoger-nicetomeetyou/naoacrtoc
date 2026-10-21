package com.naoacrtoc.core.pipeline

import com.naoacrtoc.core.util.AppLog

/**
 * 宠物人格 Prompt 构造器。
 *
 * 抽出成接口的理由：人格是**产品决策**，管道是**机制**。
 * 换人格不应该碰管道代码（ADR-001 边界精神）。
 *
 * 默认人格：简洁、略带性格、不啰嗦——小模型对长 system prompt 容易退化。
 */
class PetPromptBuilder(
    private val persona: String = DEFAULT_PERSONA,
    private val maxHistoryTurns: Int = 4,
    /**
     * prompt 模板风格：
     *  - "qwen"   ：ChatML（<|im_start|>…<|im_end|>），Qwen3 家族（前代同构型已退役）
     *  - "gemma4" ：Gemma4 canonical（<|turn>role\n…<turn|>\n），b11681 运行时
     * 风格由 ModelInstaller.PROMPT_STYLE（随模型家族）下发。
     */
    private val style: String = "qwen",
    /**
     * Qwen3 思考关闭（R-LLM-01）：在 system 尾挂官方软开关 " /no_think"。
     * 仅 qwen 风格生效（gemma4 默认关思考；LFM2 家族无此 token，勿写入 system）。
     */
    private val noThink: Boolean = false,
) : PromptBuilder {

    private val activeNoThink = noThink && style == "qwen"

    private fun systemBody(): String = if (activeNoThink) persona + " /no_think" else persona

    override fun build(userText: String, history: List<Turn>): String {
        val sb = StringBuilder()
        when (style) {
            "gemma4" -> {
                // 与 LlmBench gemma4 分支字节一致（物理已证）：
                // 内容后直接 <turn|>，无额外换行；gemma tokenizer 对
                // <|turn>/<turn|> 是特殊 token。
                sb.append("<bos><|turn>system\n")
                sb.append(systemBody())
                sb.append("<turn|>\n")
                val recent = history.takeLast(maxHistoryTurns * 2)
                for (t in recent) {
                    val role = if (t.role == Turn.Role.USER) "user" else "model"
                    sb.append("<|turn>").append(role).append('\n')
                        .append(clampText(t.text))
                        .append("<turn|>\n")
                }
                sb.append("<|turn>user\n")
                    .append(clampText(userText))
                    .append("<turn|>\n")
                sb.append("<|turn>model\n")
            }
            else -> {
                sb.append("<|im_start|>system\n")
                    .append(systemBody())
                    .append("<|im_end|>\n")

                val recent = history.takeLast(maxHistoryTurns * 2)
                for (t in recent) {
                    when (t.role) {
                        Turn.Role.USER ->
                            sb.append("<|im_start|>user\n").append(t.text).append("<|im_end|>\n")
                        Turn.Role.ASSISTANT ->
                            sb.append("<|im_start|>assistant\n").append(t.text).append("<|im_end|>\n")
                    }
                }

                sb.append("<|im_start|>user\n").append(clampText(userText)).append("<|im_end|>\n")
                sb.append("<|im_start|>assistant\n")
            }
        }
        return sb.toString()
    }

    private fun clampText(s: String): String =
        if (s.length > USER_CLAMP_CHARS) {
            AppLog.i("PetPrompt", "用户段 ${s.length} 字符钳制至 $USER_CLAMP_CHARS")
            s.take(USER_CLAMP_CHARS)
        } else {
            s
        }

    companion object {
        /**
         * 用户输入钳制长度（R-LLM-01b）。
         *
         * CJK 下 ≈1 字符/token：200 字符 ≈ 200 token，加上 system(~60)、
         * 4 轮历史(~320)、固定模板开销，总 prefill ≈ 600 token，
         * 留足 n_ctx(2048) 的生成余量，native 侧永远不会触发截断防线。
         */
        const val USER_CLAMP_CHARS = 200

        /**
         * 人格要点：
         *  - 短。0.5B 模型的长指令遵循能力很差
         *  - 要求口语化短句，便于 TTS 朗读（长难句会被切碎）
         *  - 明确"不要用 markdown"，否则 TTS 会念出符号
         */
        const val DEFAULT_PERSONA =
            "你是一只桌面宠物小猫，说话简短自然，多用口语短句，" +
                "不要使用 markdown 或符号，每句不超过二十个字。" +
                // 关键：显式要求「必须开口」。实测 0.5B 模型对短输入
                // （如「晚餐七点」）经常首个采样即 EOS → 0 字符 →
                // 空回答 → 宠物沉默。只描述人格不足以阻止这种退化。
                "无论用户说什么，你都必须用一两句中文回应，" +
                "绝对不要沉默，不要输出空白。"
    }
}