package com.naoacrtoc.core.router

/**
 * 高性能语音缓存【单例】（D-ROUTE-03 / ADR-018）。
 *
 * 全流程唯一音频缓存载体（目标架构图「一个高性能架构语音缓存」落地面）：
 *  - 输入子区 [input]：录音帧（MicCapture 采集 / 探针回环）→ VAD 帧判定 → ASR 读面
 *  - 输出子区 [output]：TTS 合成输出暂存（接续面就绪；现役播放链保留边界拼接）
 *
 * 「不进行内存复制」语义（图要求②③的语音面落点）：
 *  帧对象在各阶段间为**引用共享**（AudioRingBuffer 存 ShortArray 引用、
 *  toList 仅复制引用向量不复制帧体）；业务流程面零复制。
 *  **边界例外（唯一允许的拼接，均为系统/引擎强约束，见 ADR-018 §边界例外）**：
 *   1. ASR 引擎接口吃连续 PCM 数组 → 队列→数组单次 join（SherpaAsrEngine 边界）
 *   2. AudioTrack STATIC 先写满缓冲再 play（真机 AudioFlinger STREAM 停滞
 *      约束——D-SPRUCE 实测「生产姿势下 STREAM 接近 100% 无声」，可靠性换延迟）
 *   3. TTS 输出采样率 ≠ 播放率 → 重采样必然产生新数组
 *  以上边界以外的流程内复制一律杜绝。
 *
 * 单例性 = 进程内一个实例（object）——「一个缓存」由 INPUT/OUTPUT 两子区构成；
 * 复用 [AudioRingBuffer] 定长覆写（4096 帧默认）与线程安全面，不另造容器。
 */
object VoiceCache {

    /** 录音输入面子区（16k 帧；采集→VAD 判定→ASR 引用共享） */
    val input = AudioRingBuffer()

    /** TTS 合成输出面子区（24k 面；预留接续——现役播放链 STATIC 边界保持） */
    val output = AudioRingBuffer()

    /** 全区清空（会话引擎 init/release 时的单例复位面——N-2 单实例约束下安全） */
    fun clearAll() {
        input.clear()
        output.clear()
    }
}
