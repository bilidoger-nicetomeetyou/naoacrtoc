package com.naoacrtoc.core.router

/**
 * 高性能文本缓存（D-ROUTE-02，ADR-017）。
 *
 * 现役 ConvEngine 内散布的 `history`/`chatLog`（手工上限淘汰 while-size-
 * removeFirst）与 `llmText` 流式 token 拼接收敛为本面：
 *  - [BoundedHistory]：上限淘汰历史（超限 DROP_OLDEST——把ConvEngine 内
 *    `while (size > N) removeFirst()` 语义类化）；
 *  - [TokenBuffer]：流式 token 拼接缓冲（take 即清——合成缓冲轮转）。
 *
 * API 与原 ArrayDeque 形态**同构**（addLast/toList/getOrNull/clear）——会话
 * 主控零语义变化接入。
 */

/** 上限淘汰历史通用容器（线程安全；超限丢最旧） */
class BoundedHistory<T>(private val maxItems: Int) {

    private val lock = Any()
    private val items = ArrayDeque<T>()

    /** 追加（超限淘汰最旧） */
    fun addLast(item: T) {
        synchronized(lock) {
            items.addLast(item)
            while (items.size > maxItems) items.removeFirst()
        }
    }

    val size: Int
        get() = synchronized(lock) { items.size }

    fun isEmpty(): Boolean = synchronized(lock) { items.isEmpty() }

    /** 快照（隔离 copy） */
    fun toList(): List<T> = synchronized(lock) { items.toList() }

    /** 位置取值（越界 null） */
    fun getOrNull(index: Int): T? = synchronized(lock) { items.getOrNull(index) }

    fun clear() = synchronized(lock) { items.clear() }
}

/** 流式 token 拼接缓冲（LLM 流式收集 → 句切分流式喂入面） */
class TokenBuffer(initialCapacity: Int = 256) {

    private val sb = StringBuilder(initialCapacity)

    /** 拼 token（线程安全） */
    fun append(tok: String) {
        synchronized(sb) { sb.append(tok) }
    }

    /** 取走全部并清空（take 即清——合成缓冲轮转） */
    fun take(): String = synchronized(sb) {
        val out = sb.toString()
        sb.setLength(0)
        out
    }

    fun isNotEmpty(): Boolean = synchronized(sb) { sb.isNotEmpty() }

    /** 快照（不清空——诊断面） */
    fun snapshot(): String = synchronized(sb) { sb.toString() }

    fun clear() {
        synchronized(sb) { sb.setLength(0) }
    }
}
