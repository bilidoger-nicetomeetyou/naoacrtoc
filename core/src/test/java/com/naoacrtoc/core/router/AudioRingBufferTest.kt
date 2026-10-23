package com.naoacrtoc.core.router

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

/**
 * AudioRingBuffer 契约单测（D-ROUTE-02 C1）：
 * 同构 face（add/size/isEmpty/clear）、定长覆写 DROP_OLDEST、快照隔离、并发安全。
 */
class AudioRingBufferTest {

    private fun frame(samples: Int) = ShortArray(samples)

    @Test
    fun `push drain 同构语义`() {
        val rb = AudioRingBuffer(maxFrames = 4)
        rb.add(frame(320)); rb.add(frame(320))
        assertEquals(2, rb.size)
        assertFalse(rb.isEmpty())
        assertEquals(640L, rb.totalSamples)
        val snap = rb.toList()
        assertEquals(2, snap.size)
        rb.clear()
        assertEquals(0, rb.size)
        assertEquals(0L, rb.totalSamples)
        assertTrue("clear 后快照不受影响", snap.size == 2)
    }

    @Test
    fun `超限 DROP_OLDEST —— 旧帧被淘汰`() {
        val rb = AudioRingBuffer(maxFrames = 3)
        repeat(5) { rb.add(frame(320)) }
        assertEquals("定长：容量不超上限", 3, rb.size)
        assertEquals("总样 = 上限帧×320", 960L.toLong(), rb.totalSamples)
    }

    @Test
    fun `快照隔离 —— clear 不影响已取快照`() {
        val rb = AudioRingBuffer(maxFrames = 4)
        rb.add(frame(160)); rb.add(frame(480))
        val snap = rb.toList()
        assertEquals(listOf(160, 480), snap.map { it.size })
        rb.clear()
        assertEquals(listOf(160, 480), snap.map { it.size })
    }

    @Test
    fun `并发 push 与读 —— 无异常无越界`() {
        val rb = AudioRingBuffer(maxFrames = 128)
        val pool = Executors.newFixedThreadPool(4)
        val done = CountDownLatch(4)
        repeat(4) {
            pool.execute {
                repeat(100) { rb.add(frame(320)) ; rb.toList(); rb.size }
                done.countDown()
            }
        }
        done.await()
        pool.shutdown()
        assertEquals("4 线程×100 帧但容量上限 128 —— 覆写语义", 128, rb.size)
    }
}

private fun assertTrue(msg: String, cond: Boolean) {
    org.junit.Assert.assertTrue(msg, cond)
}
