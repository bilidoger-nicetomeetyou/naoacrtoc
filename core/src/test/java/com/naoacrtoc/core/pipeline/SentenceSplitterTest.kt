package com.naoacrtoc.core.pipeline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 句切分器单测（G-03-004 的前置）。
 * 纯 JVM，无需设备。
 */
class SentenceSplitterTest {

    @Test
    fun `中文句末标点触发切分`() {
        val s = SentenceSplitter()
        assertNull(s.push("你好呀"))
        assertNull(s.push("。"))
        val out = s.push(" ")
        assertEquals("你好呀。", out)
    }

    @Test
    fun `英文句点需后跟空格才切`() {
        val s = SentenceSplitter()
        assertNull(s.push("Hello"))
        assertNull(s.push("."))          // 标点后无字符，等下一个 token
        assertNull(s.push("wor"))        // 后跟字母，不切
        assertNull(s.push("ld"))
    }

    @Test
    fun `英文句点后跟空格触发切分且空格留在缓冲`() {
        val s = SentenceSplitter()
        s.push("Hello.")
        val out = s.push(" ")
        assertEquals("Hello.", out)      // 只消费到标点，空格留待下一句
        // 下一个句子应带上前导空格，finish 时不丢
        s.push("World.")
        assertEquals(" World.", s.push(" "))
        assertNull(s.finish())
    }

    @Test
    fun `小数点不切分`() {
        val s = SentenceSplitter()
        s.push("圆周率是 3.")
        assertNull(s.push("14")
        )
    }

    @Test
    fun `无标点长句触发硬上限 规则五`() {
        val s = SentenceSplitter(hardLimit = 20)
        var out: String? = null
        val long = "这是一段完全没有标点符号的很长的中文文本内容用来测试硬上限规则是否生效"
        for (ch in long) {
            out = s.push(ch.toString()) ?: out
        }
        assertNotNull("长度硬上限未触发切分", out)
        assertEquals(20, out!!.length)
    }

    @Test
    fun `长句逗号触发切分`() {
        val s = SentenceSplitter(commaThreshold = 10)
        var out: String? = null
        for (ch in "这是一个比较长的句子，其中包含逗号，用于测试规则三。") {
            out = s.push(ch.toString()) ?: out
        }
        // 逗号后必须有下一个字符才切
        assertNotNull(out)
        assertEquals(true, out!!.endsWith("，"))
    }

    @Test
    fun `短句逗号不切分 规则三阈值`() {
        val s = SentenceSplitter(commaThreshold = 40)
        var out: String? = null
        for (ch in "你好，世界") {
            out = s.push(ch.toString()) ?: out
        }
        assertNull("短句不应被逗号切分", out)
    }

    @Test
    fun `finish 吐出残留`() {
        val s = SentenceSplitter()
        s.push("没有结束符的残留")
        assertEquals("没有结束符的残留", s.finish())
        assertNull(s.finish())
    }

    @Test
    fun `reset 清空缓冲`() {
        val s = SentenceSplitter()
        s.push("abc")
        s.reset()
        assertNull(s.finish())
    }

    @Test
    fun `切分后保留余量不丢字`() {
        val s = SentenceSplitter()
        val text = "第一句。第二句。"
        val collected = StringBuilder()
        for (ch in text) {
            s.push(ch.toString())?.let { collected.append(it) }
        }
        s.finish()?.let { collected.append(it) }
        assertEquals(text, collected.toString())
    }
}