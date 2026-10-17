package com.naoacrtoc.core.pipeline

/**
 * 句切分器（见 `03-speech-pipeline.md` §2.1）。
 *
 * 在 LLM 的 token 流上按优先级切分出**适合朗读**的句子。
 * 纯逻辑、无 Android 依赖，可 JVM 单测。
 */
class SentenceSplitter(
    /** 规则 5：长度硬上限。小模型经常输出无标点长句，没有它 TTS 永远不出声。 */
    private val hardLimit: Int = 120,
    /** 规则 3：短句不切，避免声音碎片化 */
    private val commaThreshold: Int = 40,
) {
    private val buffer = StringBuilder()

    /**
     * 喂入增量 token。
     * @return 本次可立即送 TTS 的完整句子；没有则返回 null
     */
    fun push(token: String): String? {
        buffer.append(token)
        return flushIfReady()
    }

    /** 流结束时调用，吐出残留 */
    fun finish(): String? {
        val rest = buffer.toString().trim()
        buffer.clear()
        return rest.ifEmpty { null }
    }

    /** 重置（打断时调用） */
    fun reset() = buffer.clear()

    private fun flushIfReady(): String? {
        val s = buffer.toString()
        if (s.isEmpty()) return null

        // 规则 1/2：中英文句末标点。需后一个字符到位才切，避免把标点拆到下一句
        for (i in s.indices) {
            val c = s[i]
            val isEnd = c in ZH_END || c in EN_END
            if (!isEnd) continue
            val next = s.getOrNull(i + 1)
            if (next == null) return null                 // 标点可能还在拼接中，等下一 token
            if (c in EN_END && next != ' ' && next != '\n') continue  // Mr. / 3.14 不切
            return emit(i + 1)
        }

        // 规则 4：换行
        val nl = s.indexOf('\n')
        if (nl > 0) return emit(nl + 1)

        // 规则 3：逗号/分号，仅长句
        if (s.length >= commaThreshold) {
            for (i in s.indices) {
                val c = s[i]
                if (c in SEPARATOR && s.getOrNull(i + 1) != null) return emit(i + 1)
            }
        }

        // 规则 5：硬上限
        if (s.length >= hardLimit) return emit(hardLimit)

        return null
    }

    /** 消费前 [end) 个字符作为一句，保留余下内容继续累积 */
    private fun emit(end: Int): String {
        val sentence = buffer.substring(0, end)
        val rest = buffer.substring(end)
        buffer.setLength(0)
        buffer.append(rest)
        return sentence
    }

    companion object {
        private val ZH_END = charArrayOf('。', '！', '？', '…')
        private val EN_END = charArrayOf('.', '!', '?')
        private val SEPARATOR = charArrayOf('，', ',', '；', ';')
    }
}