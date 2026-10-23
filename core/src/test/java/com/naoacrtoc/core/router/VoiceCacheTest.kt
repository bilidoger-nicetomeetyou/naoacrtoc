package com.naoacrtoc.core.router

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * VoiceCache 单例契约单测（D-ROUTE-03 C1 / ADR-018）：
 *  - 单例唯一性（object 语义）
 *  - INPUT/OUTPUT 双子区互不干扰
 *  - 帧引用共享（零复制语义——toList 返回同帧对象引用）
 *  - clearAll 复位两面
 */
class VoiceCacheTest {

    @Test
    fun `单例语义`() {
        // object 单例：两次取到同一实例
        assertSame(VoiceCache, VoiceCache)
        assertTrue(VoiceCache.input !== VoiceCache.output)
    }

    @Test
    fun `双子区互不干扰`() {
        VoiceCache.clearAll()
        val f1 = ShortArray(320)
        val f2 = ShortArray(320)
        VoiceCache.input.add(f1)
        assertEquals(1, VoiceCache.input.size)
        assertEquals(0, VoiceCache.output.size)
        VoiceCache.output.add(f2)
        assertEquals(1, VoiceCache.output.size)
        // input 面不被 output 写入扰动
        assertEquals(1, VoiceCache.input.size)
        assertEquals(320L, VoiceCache.input.totalSamples)
        assertEquals(320L, VoiceCache.output.totalSamples)
        VoiceCache.clearAll()
        assertEquals(0, VoiceCache.input.size)
        assertEquals(0, VoiceCache.output.size)
    }

    @Test
    fun `帧引用共享（零复制语义）`() {
        VoiceCache.clearAll()
        val frame = ShortArray(4) { it.toShort() }
        VoiceCache.input.add(frame)
        val snap = VoiceCache.input.toList()
        // toList 快照持有同一帧对象（引用向量复制、帧体零复制）
        assertSame(frame, snap[0])
        snap[0][0] = 42
        assertEquals(42, frame[0].toInt())
        VoiceCache.clearAll()
    }
}
