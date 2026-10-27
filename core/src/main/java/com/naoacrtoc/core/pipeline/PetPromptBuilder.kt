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
     * 仅 qwen 风格生效（gemma4 默认关思考；其他家族无此 token，勿写入 system）。
     */
    private val noThink: Boolean = false,
) : PromptBuilder {

    private val activeNoThink = noThink && style == "qwen"

    private fun systemBody(): String =
        // DEF-8③ 历史压缩 v1（2026-10-26 用户诉求「缓存很多→多个压缩一起输入」）：
        // 超出 maxHistoryTurns 的更早轮不再静默消失——persona 尾部挂**固定恒**占位，
        // 小模型被问到被截话题时应声明「记不清了」而非幻觉。恒字符串每次 KV 前缀
        // 逐字节一致（不写具体条数——写数字会随轮数滑动变动，破坏前缀复用；
        // 实测复用 92/102 token 是 prefill 延迟基础）。
        (if (activeNoThink) persona + " /no_think" else persona) + DROPPED_HISTORY_NOTE

    override fun build(userText: String, history: List<Turn>): String =
        buildWithLang(userText, history, marker = null)

    /**
     * r7（D-QTTS-r7 §2 裁决二-4）：M2 语言标记注入——**仅 user turn 头部**，
     * system 段/历史轮字节零改动（保持 KV 前缀复用 65/68 的结构前提）。
     */
    override fun build(userText: String, history: List<Turn>, lang: String): String =
        buildWithLang(userText, history, marker = markerFor(lang))

    private fun markerFor(lang: String): String? = when (lang) {
        "zh" -> LANG_MARKER_ZH
        "en" -> LANG_MARKER_EN
        else -> null
    }

    private fun buildWithLang(userText: String, history: List<Turn>, marker: String?): String {
        // DEF-10 预算折断（2026-10-27 判定，替代贫穷的「整串切尾」防线）：
        // 旧防线 MAX_INPUT_CHARS=300 对**整条 prompt** 做截尾——system 段被砍、
        // 历史变残片 → 0.5B 模型从第 2 轮起只输出公式答（用户实测
        // 「对话几轮我就说什么他都回同一句话」，23:05-23:33 落盘 25 轮复现）。
        // 修复口径：
        //  A. system 段 + 本轮用户词**永远完整**，任何情况下不进截断；
        //  B. 历史**由新到旧**按预算装入，装不下即停（旧条目更不可能装下）；
        //  C. 每条历史钳 60 字符（「…」尾注），大文本轮也不会炸预算。
        val systemLen = systemBody().length
        val storedUser = clampText(userText)
        val userLen = storedUser.length + (marker?.length ?: 0)
        var budget = PROMPT_BUDGET_CHARS - systemLen - userLen - TEMPLATE_OVERHEAD_CHARS
        val rec = history.takeLast(maxHistoryTurns * 2)
        val kept = ArrayList<Turn>(rec.size)
        for (t in rec.reversed()) {
            val w = clampHist(t.text).length + TEMPLATE_OVERHEAD_CHARS
            if (w > budget) break
            budget -= w
            kept.add(t)
        }
        kept.reverse()
        if (rec.size > kept.size) {
            AppLog.i("PetPrompt", "prompt 预算折断: 历史 ${rec.size} 条装 ${kept.size} 条（超出 ${PROMPT_BUDGET_CHARS} 预算即停）")
        }
        val sb = StringBuilder()
        when (style) {
            "gemma4" -> {
                // 与 LlmBench gemma4 分支字节一致（物理已证）：
                // 内容后直接 <turn|>，无额外换行；gemma tokenizer 对
                // <|turn>/<turn|> 是特殊 token。
                sb.append("<bos><|turn>system\n")
                sb.append(systemBody())
                sb.append("<turn|>\n")
                for (t in kept) {
                    val role = if (t.role == Turn.Role.USER) "user" else "model"
                    sb.append("<|turn>").append(role).append('\n')
                        .append(clampHist(t.text))
                        .append("<turn|>\n")
                }
                sb.append("<|turn>user\n")
                if (marker != null) sb.append(marker).append('\n')
                sb.append(clampText(userText))
                sb.append("<turn|>\n")
                sb.append("<|turn>model\n")
            }
            else -> {
                sb.append("<|im_start|>system\n")
                    .append(systemBody())
                    .append("<|im_end|>\n")

                for (t in kept) {
                    when (t.role) {
                        Turn.Role.USER ->
                            sb.append("<|im_start|>user\n").append(clampHist(t.text)).append("<|im_end|>\n")
                        Turn.Role.ASSISTANT ->
                            sb.append("<|im_start|>assistant\n").append(clampHist(t.text)).append("<|im_end|>\n")
                    }
                }

                sb.append("<|im_start|>user\n")
                if (marker != null) sb.append(marker).append('\n')
                sb.append(clampText(userText)).append("<|im_end|>\n")
                sb.append("<|im_start|>assistant\n")
            }
        }
        AppLog.i("PetPrompt", "组装: 总=${sb.length}字符 system=$systemLen 历史=${kept.size}/${history.size}条 用户=$userLen")
        return sb.toString()
    }

    /** 历史轮钳制（预算成员；与用户段 clampText 分立，超长尾注「…」） */
    private fun clampHist(s: String): String =
        if (s.length > HISTORY_TURN_CLAMP_CHARS) {
            s.take(HISTORY_TURN_CLAMP_CHARS) + "…"
        } else {
            s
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
         * DEF-10 整串预算（2026-10-27 判定）：prompt 总字符上限。
         * n_ctx=2048 token；CJK ≈ 1 字符/token，1200 字符 ≈ 1200 token，
         * 留 ≥800 token 生成 + KV 前缀复用 keep 段余量（native 侧永不触发
         * 超限 abort——旧值 300 会把 system 头从第 2 轮起整段砍掉）。
         */
        const val PROMPT_BUDGET_CHARS = 1200

        /** 历史条目字符钳制（预算成员，超长尾注「…」） */
        const val HISTORY_TURN_CLAMP_CHARS = 60

        /** 模板壳每轮开销估算（ChatML/gemma 头尾+换行，取保守高值保预算不超） */
        const val TEMPLATE_OVERHEAD_CHARS = 26

        /** DEF-8③ 历史截断占位（persona 尾部固定挂载；恒字符串保 KV 前缀复用） */
        const val DROPPED_HISTORY_NOTE = "\n（更早的对话记录已省略）"

        /**
         * 用户输入钳制长度（R-LLM-01b）。
         *
         * CJK 下 ≈1 字符/token：200 字符 ≈ 200 token，加上 system(~60)、
         * 4 轮历史(~320)、固定模板开销，总 prefill ≈ 600 token，
         * 留足 n_ctx(2048) 的生成余量，native 侧永远不会触发截断防线。
         */
        const val USER_CLAMP_CHARS = 200

        /**
         * r7 语言标记（M2 定稿，裁决 2026-10-22 八-1）：
         * user turn 头部单行注入——`（中文）` 输出中文、`(EN)` 输出英文。
         * LangProbe v4 实测：换语轮 prefill 411/417ms ≤479 带内、服从性 8/8（含 mix 双例）。
         */
        const val LANG_MARKER_ZH = "（中文）"
        const val LANG_MARKER_EN = "(EN)"
        /** 语言值域（detectInputLanguage/AppEngines.lastDialogLanguage 共用口径） */
        const val LANG_ZH = "zh"
        const val LANG_EN = "en"

        /**
         * 人格要点：
         *  - 短。0.5B 模型的长指令遵循能力很差
         *  - 要求口语化短句，便于 TTS 朗读（长难句会被切碎）
         *  - 明确"不要用 markdown"，否则 TTS 会念出符号
         */
        const val DEFAULT_PERSONA =
            "你是一只桌面宠物小猫，说话简短自然，多用口语短句，" +
                "不要使用 markdown 或符号，每句不超过二十个字，" +
                "英文回答每句不超过十二个单词，" +
                // 关键：显式要求「必须开口」。实测 0.5B 模型对短输入
                // （如「晚餐七点」）经常首个采样即 EOS → 0 字符 →
                // 空回答 → 宠物沉默。只描述人格不足以阻止这种退化。
                // 回复语种跟随：用户本轮语言标记（r7 M2 `(EN)`/`（中文）`）——
                // 2026-10-26 DEF-5 复证：旧句「必须用中文回应」压过 EN 标记，
                // EN 输入输出 ZH（用户实测「输入 EN 输出 ZH」根因）。
                "无论用户说什么，你都必须开口说一两句——语种跟随用户本轮语言标记" +
                "（(EN)=英文，(中文)=中文），绝对不要沉默，不要输出空白。" +
                // DEF-12 对话锚（2026-10-27 用户实弹裁决「他就不是和我对话」）：
                // 病位=0.5B 从未被引导「这是对话/要回应而非复读」。补行为规范
                // 与 few-shot 示例（小模型行为锚，教科书做法）。
                "这是一次对话。要回答对方说的意思，" +
                "不要重复对方说的原话，不要自顾自说话。" +
                "对方说一句你回一句就好，不要总是反问，不要自问自答。" +
                // DEF-14（2026-10-27 用户实弹「几轮正常对话就有问题，开始重复
                // 最后的答案，最后跟他说什么都说没听清，再说一遍好吗」）：
                // chatLog 实证 21:05-09 五连「我没听清…」——0.5B 把 DEF-12 的例句
                // 学成万能答案；复读面=「说个长一点的/说另一个」三连同句。
                // 处置一：规范降位——「没听清」仅限听不清语音的场合；处置二：
                // few-shot 增加多样示范（换新内容，不重复）。
                "只有真的没听清语音时才可以说「没听清，再说一遍好吗」，" +
                "不要把这句话当作万能回答；" +
                "其余情况都要接住话往下聊，哪怕只回应一个词也好。" +
                // few-shot（对话示范，DEF-13 修订+DEF-14 扩修：原反问示例是
                // 「话痨」放大器——用户主诉「不要一直说话」。示例改回答式+
                // 短回应锚+多样锚）
                "示例对话一：用户问\"你好\"，你说\"你好呀\"；" +
                "示例对话二：用户说\"Hello\"，你说\"Hi, nice to see you\"；" +
                "示例对话三：用户说\"再说一个别的\"，你换一个新的内容，不要重复刚才说过的话"
    }
}

/**
 * r7 输入语言判定（D-QTTS-r7 §2 裁决二-1/2）。
 *
 * 规则（裁决冻结语义，勿改判定顺序）：
 *  - 输入 [input] **trim 后的首部**最多 10 个 code point 逐字判定，配对即停；
 *  - `A–Z` / `a–z` → "en"；CJK 统一汉字（U+4E00–U+9FFF）及扩展 A（U+3400–U+4DBF）→ "zh"；
 *  - 其它字符（空白/标点/数字/emoji/全角拉丁等）**计入位置但不判定**；
 *    emoji 代理对（双 char）按 1 个 code point 计；
 *  - 10 code point 内无可判定 → 回退 [fallback]（生产传 `AppEngines.lastDialogLanguage`）；
 *  - [fallback] 非 "zh"/"en" 或输入为空串 → "en"（终值兜底）。
 *
 * 输入源口径：文字=原始 string 首部；语音=ASR `finish()` 最终文本首部；
 * 中间结果（partial heard）不参与判定。
 */
fun detectInputLanguage(input: String, fallback: String = PetPromptBuilder.LANG_EN): String {
    val validFallback = if (fallback == PetPromptBuilder.LANG_ZH || fallback == PetPromptBuilder.LANG_EN) {
        fallback
    } else {
        PetPromptBuilder.LANG_EN
    }
    val s = input.trim()
    var index = 0
    var codePointsSeen = 0
    while (index < s.length && codePointsSeen < 10) {
        val cp = s.codePointAt(index)
        when {
            cp in 'A'.code..'Z'.code || cp in 'a'.code..'z'.code -> return PetPromptBuilder.LANG_EN
            cp in 0x4E00..0x9FFF || cp in 0x3400..0x4DBF -> return PetPromptBuilder.LANG_ZH
        }
        codePointsSeen++
        index += Character.charCount(cp)
    }
    return validFallback
}