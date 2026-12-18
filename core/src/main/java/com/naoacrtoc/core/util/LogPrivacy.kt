package com.naoacrtoc.core.util

/**
 * 日志脱敏工具（隐私约束：日志只承载状态、计数、长度、阶段与有界错误码）。
 *
 * 禁止把用户语音转写、模型回复、TTS 句子、试听文本、prompt、聊天内容或原始异常
 * message 拼进日志。需要文本上下文时只记录长度（[textMeta]）；需要错误上下文时
 * 只记录清洗后的异常类简单名（[errorCode]），不记录 message 或堆栈对象。
 *
 * 该工具是纯 Kotlin 逻辑，不引入 SDK、权限、文件落盘或网络上传。
 */
object LogPrivacy {
    /** 日志中的文本摘要：只包含长度，不含任何原文字符。 */
    fun textMeta(text: String?): String = "len=${text?.length ?: 0}"

    /**
     * 有限错误码：取异常类简单名并清洗为 `[A-Za-z0-9_]`，最长 [MAX_ERROR_CODE] 字符。
     * 空值/匿名类简单名为空时回退为 `Throwable`；永不读取 `Throwable.message`。
     */
    fun errorCode(t: Throwable?): String {
        val simple = t?.javaClass?.simpleName.orEmpty()
        val safe = buildString {
            for (ch in simple) {
                if (ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '_') append(ch)
                if (length >= MAX_ERROR_CODE) break
            }
        }
        return safe.ifEmpty { "Throwable" }
    }

    private const val MAX_ERROR_CODE = 48
}
