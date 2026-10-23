package com.naoacrtoc.core.router

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/** BoundedHistory / TokenBuffer 契约单测（D-ROUTE-02 C1） */
class TextBufferTest {

    @Test
    fun `历史上限淘汰 —— 超限丢最旧`() {
        val h = BoundedHistory<Int>(maxItems = 3)
        listOf(1, 2, 3, 4, 5).forEach { h.addLast(it) }
        assertEquals(3, h.size)
        assertEquals(listOf(3, 4, 5), h.toList())
    }

    @Test
    fun `getOrNull 越界 null —— 快照隔离`() {
        val h = BoundedHistory<String>(maxItems = 2)
        h.addLast("a"); h.addLast("b"); h.addLast("c")
        assertEquals("b", h.getOrNull(0))
        assertEquals("c", h.getOrNull(1))
        assertNull(h.getOrNull(2))
        val snap = h.toList()
        h.clear()
        assertEquals(listOf("b", "c"), snap)
    }

    @Test
    fun `TokenBuffer take 即清 —— 流式轮转`() {
        val t = TokenBuffer()
        t.append("你"); t.append("好")
        assertEquals("你好", t.snapshot())
        assertEquals("你好", t.take())
        assertFalse(t.isNotEmpty())
        assertEquals("", t.take())
        assertTrue("take 后缓冲为空", !t.isNotEmpty())
    }

    private fun assertTrue(msg: String, cond: Boolean) {
        org.junit.Assert.assertTrue(msg, cond)
    }
}
