package com.naoacrtoc.core.util

/**
 * PCM 采样率转换（线性插值，无外部依赖）。
 *
 * ## 为什么必须做（2026-10-19 一加5T 实测）
 *
 * VITS 输出 8kHz。以 8kHz 建 AudioTrack 时，OnePlus 音频策略会把它
 * 匹配到 **8kHz type=1 (DIRECT) 输出线程**；历史会话残留的同规格
 * DIRECT 线程的 Output device 可能是 `AUDIO_DEVICE_NONE`
 * —— 落到这种线程上的轨道**写入成功但物理无声**（间歇出现，
 * 这就是「说话中但没声音」）。16kHz 轨道走普通 48kHz MIXER，
 * 无此问题（回环后台/前台均验证有真实声学输出）。
 *
 * 全 app 的播放统一升到 16kHz：让 8k 轨道不复存在。
 */
object PcmResample {

    /** 浮点 PCM 线性插值重采样 */
    fun linearFloat(input: FloatArray, srcSr: Int, dstSr: Int): FloatArray {
        if (srcSr == dstSr || input.isEmpty()) return input
        val out = FloatArray((input.size.toLong() * dstSr / srcSr).toInt())
        val step = srcSr.toDouble() / dstSr
        for (i in out.indices) {
            val pos = i * step
            val idx = pos.toInt()
            val frac = (pos - idx).toFloat()
            val a = input.getOrElse(idx) { 0f }
            val b = input.getOrElse(idx + 1) { a }
            out[i] = a + (b - a) * frac
        }
        return out
    }

    /** 16bit PCM 线性插值重采样 */
    fun linearShort(input: ShortArray, srcSr: Int, dstSr: Int): ShortArray {
        if (srcSr == dstSr || input.isEmpty()) return input
        val out = ShortArray((input.size.toLong() * dstSr / srcSr).toInt())
        val step = srcSr.toDouble() / dstSr
        for (i in out.indices) {
            val pos = i * step
            val idx = pos.toInt()
            val frac = (pos - idx).toFloat()
            val a = input.getOrElse(idx) { 0 }
            val b = input.getOrElse(idx + 1) { a }
            out[i] = (a + (b - a) * frac).toInt().coerceIn(-32768, 32767).toShort()
        }
        return out
    }
}
