package com.naoacrtoc.core.util

import android.content.Context
import android.util.Log

/**
 * 统一日志出口。
 *
 * 隐私约束（ADR-006 衍生）：**禁止记录原始音频内容、用户语音转写全文、模型 prompt 内容**。
 * 只允许记录状态迁移、时长、错误码。
 */
object AppLog {
    private const val PREFIX = "naoacrtoc"

    fun init(@Suppress("UNUSED_PARAMETER") ctx: Context) = Unit

    fun i(tag: String, msg: String) = Log.i(PREFIX, "[$tag] $msg")
    fun w(tag: String, msg: String) = Log.w(PREFIX, "[$tag] $msg")
    fun e(tag: String, msg: String, t: Throwable? = null) = Log.e(PREFIX, "[$tag] $msg", t)
}