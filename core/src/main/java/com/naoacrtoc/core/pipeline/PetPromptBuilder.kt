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
     * Qwen3 思考关闭（R-LLM-01）：在 system 尾挂官方软开关 " /no_think"。
     * 实测：空闭合块注入无效（think 照跑、96 token 预算被思考吃穿）；
     * 软开关方案六问全直答、生成 40.7 字符/s。qwen2.5 上此开关 tokenizer
     * 会切成普通字符（无副作用），故仅在使用 Qwen3 系模型时为 true。
     */
    private val noThink: Boolean = false,
) : PromptBuilder {

    override fun build(userText: String, history: List<Turn>): String {
        val sb = StringBuilder()
        sb.append("<|im_start|>system\n")
            .append(if (noThink) persona + " /no_think" else persona)
            .append("<|im_end|>\n")

        // 用户段在最前端钳制（R-LLM-01b）：此前 LlamaLlmPort 对**整条 prompt**
        // takeLast(300)，超长时把 system 人格与 <|im_start|> 模板标记一起切掉，
        // prefill 输入变成残缺模板（389→300 实证那轮回复即退化）。
        // 在 builder 层先钳用户段，保住模板完整性；port 层 takeLast 退化为
        // 永不触发的最后防线（native abort 防护）。
        val clamped = if (userText.length > USER_CLAMP_CHARS) {
            AppLog.i("PetPrompt", "用户段 ${userText.length} 字符钳制至 $USER_CLAMP_CHARS")
            userText.take(USER_CLAMP_CHARS)
        } else {
            userText
        }

        // 只带最近 N 轮，避免上下文膨胀挤占 n_ctx（移动端预算有限）
        val recent = history.takeLast(maxHistoryTurns * 2)
        for (t in recent) {
            when (t.role) {
                Turn.Role.USER ->
                    sb.append("<|im_start|>user\n").append(t.text).append("<|im_end|>\n")
                Turn.Role.ASSISTANT ->
                    sb.append("<|im_start|>assistant\n").append(t.text).append("<|im_end|>\n")
            }
        }

        sb.append("<|im_start|>user\n").append(clamped).append("<|im_end|>\n")
        sb.append("<|im_start|>assistant\n")
        return sb.toString()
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