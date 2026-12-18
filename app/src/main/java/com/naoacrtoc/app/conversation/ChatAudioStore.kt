package com.naoacrtoc.app.conversation

import android.content.Context
import com.naoacrtoc.core.util.AppLog
import com.naoacrtoc.core.util.LogPrivacy
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicLong

/**
 * 聊天音频持久化（DEF-8④，2026-10-26 用户要求）：
 * 「对话时播放的声音保存，点播放时就播放对应的，不重复转换」。
 *
 * - 每条 [ChatEntry] 的音频（宠物整句合成 / 用户录音原声）落**无损 WAV**
 *   （PCM16 单声道，44 字头带真实采样率）至 `files/chat-audio/`；
 * - 恢复面**lazy 读盘**：JSON 只记文件名键，播放点击时才解码——
 *   50 条上限的常驻内存占用不变（audio=null + audioFile 非空即显 ▶）；
 * - 文件名 `<seq>-<role>-<ts>.wav`（seq 单调自增——同毫秒 ts 碰撞免疫）；
 * - [prune]：落盘时清孤儿（chatLog 50 上限淘汰面产生的残留文件）。
 *
 * 触达面纪律（F-15）：纯 IO 组件、零跨模块引用（不在路由/模块契约面——
 * 聊天页数据管道的私域持久化层）。
 *
 * 根目录 = `files/` 下 [DIR]（两处实例化——ConversationEngine 轮末写面 /
 * AppEngines persist 清扫面——传 Context 保证同根）。
 */
class ChatAudioStore(context: Context) {

    private val root: File = File(context.filesDir, DIR).apply { mkdirs() }
    private val seq = AtomicLong(0)

    /**
     * PCM → WAV 落盘。
     * @return 生成的文件名（null=入参空/写入失败——调用方按 null 跳过）
     */
    fun save(pcm: ShortArray, sampleRate: Int, role: String, ts: Long): String? {
        if (pcm.isEmpty()) return null
        val name = "${seq.incrementAndGet()}-$role-$ts.wav"
        val f = File(root, name)
        return runCatching {
            RandomAccessFile(f, "rw").use { raf ->
                raf.write(wavHeader(pcm.size, sampleRate))
                val bytes = ByteArray(pcm.size * 2)
                for (i in pcm.indices) {
                    val v = pcm[i].toInt()
                    bytes[i * 2] = (v and 0xFF).toByte()
                    bytes[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
                }
                raf.write(bytes)
            }
            name
        }.onFailure { e ->
            AppLog.w("ChatAudio", "WAV 落盘失败 $name: code=${LogPrivacy.errorCode(e)}")
            f.delete()
        }.getOrNull()
    }

    /**
     * WAV → PCM（lazy 读盘，回放时调用）。
     * @return (pcm, sampleRate)；missing/损坏返回 null（UI 面按无音频处理）
     */
    fun load(name: String): Pair<ShortArray, Int>? {
        val f = File(root, name)
        if (!f.exists()) return null
        return runCatching {
            val bytes = f.readBytes()
            // 44 字节标准 WAV 头（本 store 自己写入的格式自洽）
            val pcmBytes = bytes.copyOfRange(44, bytes.size)
            val out = ShortArray(pcmBytes.size / 2)
            for (i in out.indices) {
                out[i] =
                    (((pcmBytes[i * 2].toInt() and 0xFF) or (pcmBytes[i * 2 + 1].toInt() shl 8))
                        .toShort())
            }
            val sr =
                (bytes[24].toInt() and 0xFF) or ((bytes[25].toInt() and 0xFF) shl 8) or
                    ((bytes[26].toInt() and 0xFF) shl 16) or ((bytes[27].toInt() and 0xFF) shl 24)
            out to sr
        }.onFailure { e ->
            AppLog.w("ChatAudio", "WAV 读取失败 $name: code=${LogPrivacy.errorCode(e)}")
        }.getOrNull()
    }

    /** 清孤儿：shadow 保留集之外的文件删除（clearAll=传空集） */
    fun prune(keepNames: Set<String>) {
        val files = root.listFiles() ?: return
        var removed = 0
        for (f in files) {
            if (f.name !in keepNames) {
                if (f.delete()) removed++
            }
        }
        if (removed > 0) AppLog.i("ChatAudio", "音频孤儿清扫 $removed 个（保留 ${keepNames.size}）")
    }

    private fun wavHeader(totalPcm: Int, sampleRate: Int): ByteArray {
        val dataSize = totalPcm * 2
        val h = ByteArray(44)
        fun put32(off: Int, v: Int) {
            h[off] = (v and 0xFF).toByte(); h[off + 1] = ((v shr 8) and 0xFF).toByte()
            h[off + 2] = ((v shr 16) and 0xFF).toByte(); h[off + 3] = ((v shr 24) and 0xFF).toByte()
        }
        fun put16(off: Int, v: Int) {
            h[off] = (v and 0xFF).toByte(); h[off + 1] = ((v shr 8) and 0xFF).toByte()
        }
        "RIFF".toByteArray().copyInto(h, 0)
        put32(4, 36 + dataSize)
        "WAVE".toByteArray().copyInto(h, 8)
        "fmt ".toByteArray().copyInto(h, 12)
        put32(16, 16)                    // fmt 块长度
        put16(20, 1)                     // PCM
        put16(22, 1)                     // 单声道
        put32(24, sampleRate)
        put32(28, sampleRate * 2)        // byte rate（16bit 单声道 = sr*2）
        put16(32, 2)                     // block align
        put16(34, 16)                    // bits per sample
        "data".toByteArray().copyInto(h, 36)
        put32(40, dataSize)
        return h
    }

    companion object {
        private const val DIR = "chat-audio"
    }
}
