package com.naoacrtoc.app.conversation

import com.naoacrtoc.core.pipeline.CannedTemplateGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiteRepliesTest {

    @Test
    fun `chinese greeting stays chinese`() {
        val r = LiteReplies.reply("你好", "zh")
        assertTrue(r.contains("你好"))
        assertTrue(r.any { it.code in 0x4E00..0x9FFF })
    }

    @Test
    fun `english greeting stays english`() {
        assertEquals("Hi, I'm here.", LiteReplies.reply("hello", "en"))
    }

    @Test
    fun `weather is explicitly unsupported`() {
        assertTrue(LiteReplies.reply("今天天气怎么样", "zh").contains("天气"))
        assertTrue(LiteReplies.reply("what's the weather?", "en").contains("weather"))
    }

    @Test
    fun `ascii keyword uses word boundary`() {
        val r = LiteReplies.reply("this is a test", "en")
        assertFalse(r.contains("Hi, I'm here"))
        assertTrue(r.contains("Lite mode"))
    }

    @Test
    fun `same input gives same reply`() {
        val a = LiteReplies.reply("随便说点什么", "zh")
        val b = LiteReplies.reply("随便说点什么", "zh")
        assertEquals(a, b)
    }

    @Test
    fun `empty input is handled`() {
        assertEquals("我在。", LiteReplies.reply("   ", "zh"))
        assertEquals("I'm here.", LiteReplies.reply("", "en"))
    }

    @Test
    fun `all replies avoid canned template gate`() {
        val inputs = listOf(
            "你好", "名字", "会什么", "几点", "日期", "天气", "谢谢", "再见",
            "喜欢你", "难过", "累了", "饿了", "晚安", "开心", "生气", "笑话",
            "音乐", "这是问题吗？", "随便说点什么", "",
        )
        for (input in inputs) {
            for (lang in listOf("zh", "en")) {
                val reply = LiteReplies.reply(input, lang)
                assertTrue("blank reply for [$input/$lang]", reply.isNotBlank())
                assertTrue("too long for [$input/$lang]: $reply", reply.length <= 90)
                assertFalse("canned for [$input/$lang]: $reply", CannedTemplateGate.isCanned(reply))
            }
        }
    }

    @Test
    fun `english replies do not contain cjk`() {
        val inputs = listOf("hello", "weather", "thank you", "bye", "unknown text")
        for (input in inputs) {
            val reply = LiteReplies.reply(input, "en")
            assertFalse("CJK in EN reply for [$input]: $reply", reply.any { it.code in 0x4E00..0x9FFF })
        }
    }
}
