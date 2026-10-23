package com.naoacrtoc.core.router

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * RouteTable 择档契约单测（D-ROUTE-02 C1）：
 * 与 D-ROUTE-01 SpeechRouter.selectTts 同构语义——判据缺清单 / 就绪命中 /
 * 无候选显式失败（F-02：不静默）。
 */
class RouteTableTest {

    private fun entry(id: String, missing: List<String>) =
        RouteTable.RouteEntry(engineId = id, readiness = { missing }, newEngine = { Object() })

    @Test
    fun `首个就绪候选命中`() {
        val hit = RouteTable.select(
            "asr",
            listOf(entry("a", listOf("enc.onnx")), entry("b", emptyList())),
        )
        assertNotNull(hit)
        assertEquals("b", hit!!.engineId)
    }

    @Test
    fun `全 fail —— null（调用方显式失败口径）`() {
        val hit = RouteTable.select(
            "tts",
            listOf(entry("k1", listOf("cmn_dict")), entry("k2", listOf("model.onnx"))),
        )
        assertNull(hit)
    }

    @Test
    fun `同序 —— 判据就绪者中首个优先`() {
        val hit = RouteTable.select(
            "llm",
            listOf(entry("p1", emptyList()), entry("p2", emptyList())),
        )
        assertEquals("p1", hit!!.engineId)
    }

    @Test
    fun `空候选表 —— null`() {
        assertNull(RouteTable.select<Any>("vad", emptyList()))
    }
}
