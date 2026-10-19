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
) : PromptBuilder {

    override fun build(userText: String, history: List<Turn>): String {
        val sb = StringBuilder()
        sb.append("<|im_start|>system\n").append(persona).append("<|im_end|>\n")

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

        sb.append("<|im_start|>user\n").append(userText).append("<|im_end|>\n")
        sb.append("<|im_start|>assistant\n")
        return sb.toString()
    }

    companion object {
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