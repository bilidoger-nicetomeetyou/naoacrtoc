package com.naoacrtoc.core.pipeline

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * DEF-18 模板句判据门禁（G-18-001 断言承载）。
 *
 * 正例 = 2026-10-27 chatLog 七轮**实测原句**（用户复测主诉面）；
 * 反例 = 正常答文/长答文/非模板短句（防误伤面）。
 */
class CannedTemplateGateTest {

    @Test
    fun `实测模板句全部命中`() {
        // 21:26-39 chatLog 原文（LLM 返回物证）
        assertTrue(CannedTemplateGate.isCanned("嗯，有什么想聊的吗？"))
        assertTrue(CannedTemplateGate.isCanned("出发，有什么想聊的吗？"))
        assertTrue(CannedTemplateGate.isCanned("四D，有什么想聊的吗？"))
        assertTrue(CannedTemplateGate.isCanned("嗯，你这么说，我明白了。"))
        assertTrue(CannedTemplateGate.isCanned("嗯，你这样说话，我理解了。"))
    }

    @Test
    fun `正常短答不误伤`() {
        assertFalse(CannedTemplateGate.isCanned("睡得香呀！"))
        assertFalse(CannedTemplateGate.isCanned("今天天气不错。"))
        assertFalse(CannedTemplateGate.isCanned("好呀，我们去散步吧。"))
        assertFalse(CannedTemplateGate.isCanned(""))
    }

    @Test
    fun `长答文中命中模板词不误伤`() {
        // >24 字：正常对话答复普遍长度，模板词只是句中偶然出现
        val long = "我明白了，你说的这个问题可以从三个角度来分析：先看数据结构，" +
            "再看调度策略，最后考虑缓存一致性。"
        assertTrue(long.length > CannedTemplateGate.MAX_LEN)
        assertFalse(CannedTemplateGate.isCanned(long))
    }

    @Test
    fun `判定边界为短句上限`() {
        val head = "我明白了"
        val padTo = CannedTemplateGate.MAX_LEN - head.length
        val atLimit = head + "啊".repeat(padTo)
        assertTrue(atLimit.length == CannedTemplateGate.MAX_LEN)
        assertTrue(CannedTemplateGate.isCanned(atLimit))
        assertFalse(CannedTemplateGate.isCanned(atLimit + "啊"))
    }
}
