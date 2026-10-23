package com.naoacrtoc.core.router

/**
 * 高性能语音缓存（D-ROUTE-02，ADR-017）——**定长覆写环形缓冲**。
 *
 * 替代原 ConvEngine 内 `ConcurrentLinkedQueue<ShortArray>`（无上限——长录音
 * 面 OOM 风险；「缓存」与「会话主控」耦合）。语义：
 *  - 定长上限 [maxFrames]（默认 4096 帧 = 4096×320 采样 ≈ 82s @16k，覆盖
 *    现役探针最长激励），超限 **DROP_OLDEST**（观测面语义：最剪两端静音）；
 *  - 线程安全：采集线程 push、监视/主协程读（synchronized 全门）；
 *  - API 与原队形**同构**（add/clear/size/isEmpty/toList）——会话主控零语义
 *    变化接入，仅 totalSamples/size 计算换为 O(1) 缓存值。
 *
 * 消费面（图落地面）：录音（MicCapture 帧）、流式回环（StreamingSynthesizer）、
 * 探针注入（convtest wav 帧）。
 */
class AudioRingBuffer(private val maxFrames: Int = DEFAULT_MAX_FRAMES) {

    private val lock = Any()
    private val frames = ArrayDeque<ShortArray>(maxFrames)
    private var samplesTotal = 0L

    /** 帧/320 采样 @16k（与 MicCapture.frameSize=320 对齐）；可容纳秒数 ≈ maxFrames×320/16000 */
    companion object {
        /** ~82s @16k（4096×320）；探针最低 4x 馀量 */
        const val DEFAULT_MAX_FRAMES = 4096
    }

    /** push 一帧（超限淘汰最旧帧）；线程安全 */
    fun add(frame: ShortArray) {
        synchronized(lock) {
            if (frames.size >= maxFrames) {
                val dropped = frames.removeFirstOrNull()
                if (dropped != null) samplesTotal -= dropped.size
            }
            frames.addLast(frame)
            samplesTotal += frame.size
        }
    }

    /** 现存帧数 */
    val size: Int
        get() = synchronized(lock) { frames.size }

    /** 缓存为空? */
    fun isEmpty(): Boolean = synchronized(lock) { frames.isEmpty() }

    /** 缓存内总采样数（O(1) 缓存值——原实现 sumOf 遍历 O(n)） */
    val totalSamples: Long
        get() = synchronized(lock) { samplesTotal }

    /** 帧快照（隔离 copy——后续 clear 不影响读面） */
    fun toList(): List<ShortArray> = synchronized(lock) {
        frames.toList()
    }

    /** 清空（总样数归零） */
    fun clear() = synchronized(lock) {
        frames.clear()
        samplesTotal = 0L
    }
}
