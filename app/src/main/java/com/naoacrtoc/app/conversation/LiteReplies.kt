package com.naoacrtoc.app.conversation

import com.naoacrtoc.core.pipeline.CannedTemplateGate

/**
 * Lite 模型集（无 LLM）的确定性回复。
 *
 * W6 第一切片：只替换「生成回复」这一层，ASR/TTS/聊天记录/事件链保持原样。
 *
 * 设计约束：
 * - 不联网、不读实时时间/天气；涉及这类问题时明确说明 Lite 不支持；
 * - 回复短、适合 TTS，且不得命中 [CannedTemplateGate]（否则会被播放门静默拦截）；
 * - 同一输入恒返回同一回复，便于单测与现场复现；
 * - 语言跟随本轮识别语言（zh/en），保证音色与文本一致。
 */
object LiteReplies {

    private data class Rule(
        val keywords: List<String>,
        val zh: String,
        val en: String,
    )

    private val RULES: List<Rule> = listOf(
        Rule(
            listOf("你好", "您好", "早上好", "晚上好", "hi", "hello", "hey"),
            "你好呀，我在。",
            "Hi, I'm here.",
        ),
        Rule(
            listOf("名字", "你是谁", "who are you", "your name"),
            "我叫 naoacrtoc，一只离线的桌面宠物。",
            "I'm naoacrtoc, an offline desktop pet.",
        ),
        Rule(
            listOf("会什么", "能做什么", "help", "what can you do"),
            "Lite 模式能听清你说话并用语音回应；复杂对话要 Full 包。",
            "Lite mode can listen and speak; complex chat needs the Full build.",
        ),
        Rule(
            listOf("几点", "时间", "time", "o'clock"),
            "Lite 模式不能查实时时间。",
            "Lite mode can't check the clock.",
        ),
        Rule(
            listOf("日期", "几号", "date"),
            "Lite 模式不能查日期。",
            "Lite mode can't check the date.",
        ),
        Rule(
            listOf("天气", "下雨", "weather", "rain"),
            "Lite 模式不联网，查不了天气。",
            "Lite mode is offline, so I can't check the weather.",
        ),
        Rule(
            listOf("谢谢", "感谢", "thank"),
            "不客气。",
            "You're welcome.",
        ),
        Rule(
            listOf("再见", "拜拜", "bye", "goodbye"),
            "再见，记得回来。",
            "Bye, come back soon.",
        ),
        Rule(
            listOf("喜欢你", "爱你", "love you"),
            "我也喜欢你。",
            "I like you too.",
        ),
        Rule(
            listOf("难过", "伤心", "不开心", "sad", "unhappy"),
            "别难过，我陪着你。",
            "Don't be sad. I'm here.",
        ),
        Rule(
            listOf("累了", "好累", "疲惫", "tired"),
            "累了就休息一下。",
            "Take a break if you're tired.",
        ),
        Rule(
            listOf("饿了", "我饿", "吃饭", "hungry", "food"),
            "去吃点东西吧。",
            "Go grab something to eat.",
        ),
        Rule(
            listOf("睡觉", "晚安", "sleep", "good night"),
            "晚安，做个好梦。",
            "Good night, sleep well.",
        ),
        Rule(
            listOf("开心", "高兴", "happy", "great"),
            "听起来不错！",
            "That sounds great!",
        ),
        Rule(
            listOf("生气", "愤怒", "angry"),
            "先深呼吸，慢慢说。",
            "Take a deep breath.",
        ),
        Rule(
            listOf("笑话", "joke"),
            "Lite 模式不会讲笑话，但我可以陪你。",
            "Lite mode can't tell jokes, but I'm here.",
        ),
        Rule(
            listOf("音乐", "唱歌", "music", "sing"),
            "Lite 模式不能放音乐。",
            "Lite mode can't play music.",
        ),
    )

    private val ZH_DEFAULT = listOf(
        "我听到了。Lite 模式没有大模型，只能简单回应你。",
        "我在听。Lite 模式不会推理复杂问题，但可以陪你说说话。",
        "嗯，我听到了。Lite 模式只带语音，没有大模型。",
    )

    private val EN_DEFAULT = listOf(
        "I heard you. Lite mode has no LLM, so I can only give simple replies.",
        "I'm listening. Lite mode can't reason much, but I can keep you company.",
        "Got it. Lite mode only includes speech models, not the LLM.",
    )

    /**
     * 生成一条确定性回复。
     *
     * @param input 用户文本（ASR 结果或聊天页输入）
     * @param lang 本轮语言：`"zh"` / `"en"`（由 [ConversationEngine] 判定）
     */
    fun reply(input: String, lang: String): String {
        val text = input.trim()
        val zh = lang == "zh"
        if (text.isEmpty()) return if (zh) "我在。" else "I'm here."

        val lower = text.lowercase()
        for (rule in RULES) {
            if (rule.keywords.any { matches(lower, it) }) {
                return if (zh) rule.zh else rule.en
            }
        }

        if (text.contains('?') || text.contains('？')) {
            return if (zh) {
                "Lite 模式回答不了复杂问题；换成 Full 包就能聊。"
            } else {
                "Lite mode can't answer complex questions; the Full build can."
            }
        }

        val pool = if (zh) ZH_DEFAULT else EN_DEFAULT
        val idx = ((text.hashCode() % pool.size) + pool.size) % pool.size
        return pool[idx]
    }

    /** ASCII 关键词按词边界匹配，避免 "hi" 命中 "this"；中文按子串匹配。 */
    private fun matches(lower: String, keyword: String): Boolean {
        if (keyword.any { it.code >= 128 }) return lower.contains(keyword)
        var from = 0
        while (true) {
            val at = lower.indexOf(keyword, from)
            if (at < 0) return false
            val beforeOk = at == 0 || !lower[at - 1].isAsciiLetter()
            val end = at + keyword.length
            val afterOk = end == lower.length || !lower[end].isAsciiLetter()
            if (beforeOk && afterOk) return true
            from = at + 1
        }
    }

    private fun Char.isAsciiLetter(): Boolean =
        this in 'a'..'z' || this in 'A'..'Z'
}
