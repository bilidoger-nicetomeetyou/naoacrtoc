package com.naoacrtoc.core.pipeline

/**
 * DEF-18 模板句判据件（2026-10-27「深入研究之前工作的失败」）。
 *
 * 背景：0.5B 对短/乱输入的**产出空间封闭成模板集**——实测（21:26-39 七轮）：
 *
 *  - 「哦」→「嗯，有什么想聊的吗？」
 *  - 「出发PERSUITION」→「出发，有什么想聊的吗？」
 *  - 「啊」→「嗯，你这么说，我明白了。」
 *  - 「嗯」→「嗯，你这样说话，我理解了。」
 *
 * DEF-14 的 persona 劝告（「没听清」降位）只换**词汇皮**，结构不变（echo+
 * 填充尾）——prompt 面劝告对小容量模型无效，**确定性后处理才是钉子**。
 *
 * 判据 = **短句（≤[MAX_LEN] 字）+ 命中模板短语**复合：
 *  - 短句上限保证正常答文（普遍长于 24 字）中偶然出现这些词不误伤；
 *  - 短语表取自实测模板集（含前缀「有什么想聊」「你这么说」「你这样说话」
 *    与尾句「我明白了」「我理解了」——中英混形态暂不覆盖，登记残留）。
 *
 * 纯逻辑、无 Android 依赖，JVM 单测见 `CannedTemplateGateTest`。
 */
object CannedTemplateGate {

    /** 短句上限（字）。长答文中命中模板词不算模板（防误伤）。 */
    const val MAX_LEN: Int = 24

    /** 实测模板短语集（2026-10-27 chatLog 七轮实证）。 */
    val PHRASES: List<String> = listOf(
        "有什么想聊",
        "你这样说话",
        "你这么说",
        "我明白了",
        "我理解了",
    )

    /**
     * 是否命中模板句。
     * 消费面：ConversationEngine 播放门（不播不收集）+ history 断链（不进
     * prompt 记忆）——两面共用本判据，保证「不出声」与「不进记忆」一致。
     */
    fun isCanned(text: String): Boolean {
        if (text.length > MAX_LEN) return false
        for (p in PHRASES) if (text.contains(p)) return true
        return false
    }
}
