package com.naoacrtoc.app.conversation

import com.naoacrtoc.core.pipeline.Turn
import com.naoacrtoc.core.router.BoundedHistory
import com.naoacrtoc.core.router.TokenBuffer

/**
 * 高性能文本缓存【单例】（D-ROUTE-03 / ADR-018）。
 *
 * 全流程唯一文本缓存载体（目标架构图「一个高性能架构文本缓存」落地面）：
 *  - [history]：LLM 上下文轮视图（8 上限——淘汰语义内置 BoundedHistory）
 *  - [chatLog]：聊天页 bubble 视图（50 上限——与 LLM 上下文解耦，带每轮音频）
 *  - [token]：流式 token 缓冲（take 即清；接续面就绪）
 *
 * 「不进行内存复制」语义（图要求③的文本面落点）：
 *  addLast/迭代均为引用共享；快照面（historySnapshot/chatSnapshot）为 UI 安全
 *  边界例外（上限小、线程安全快照语义——ADR-018 §边界例外）。
 *
 * 位置 = app 层（ChatEntry 是 app 类型；core 零 app 依赖）——底层组件全部
 * 复用 core/router（BoundedHistory/TokenBuffer），不另造容器。
 */
object TextCache {

    /** LLM 上下文视图（8 轮上限） */
    val history = BoundedHistory<Turn>(maxItems = 8)

    /** 聊天页 bubble 视图（50 条上限——微信式对话页数据源） */
    val chatLog = BoundedHistory<ChatEntry>(maxItems = 50)

    /** 流式 token 拼接缓冲（接续面就绪） */
    val token = TokenBuffer()

    /** 全视图清空（会话引擎 init 复位面——N-2 单实例约束下安全） */
    fun clearAll() {
        history.clear()
        chatLog.clear()
        token.clear()
    }
}
