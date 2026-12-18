package com.naoacrtoc.app.speech

import android.content.Context
import com.naoacrtoc.core.util.AppLog
import com.naoacrtoc.core.util.LogPrivacy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * DEF-13c 一次性实验件（2026-10-27 用户实报「我就跟他说一句,聊天记录没有;
 * 七/刀/哦/咱们 都不是我说的」）：
 *
 * 实况定案：VAD 触帧≠真人声（环境瞬音误触帧 35-48 进链出「七/刀」杂答）、
 * 0 帧≠无人声（用户真声低电平 Silero 概率落灰区 0.4-0.7 → 0 帧被 DEF-13
 * 静默拦截刀连坐丢弃）。ASR 侧已有自动增益（17-29×）但 VAD 直挂原始浮点
 * ——两端口径不一致。
 *
 * 本探针回答「前端增益能不能救回低电平真声」：取 DEF-8④ 落盘的**真人录音**
 * WAV（chat-audio 目录下带 -user- 名的文件，最接近用户实况），做多档增益 ×
 * Silero 扫描，打印每档「语音帧数/总帧/触判率」曲线——生产参数从此拍板。
 *
 * 入口：`--ez vadgainprobe true`（Probe 类：Debug-only，无静默回落）
 */
object VadGainProbe {
    private const val TAG = "VadGainProbe"

    /** 接近生产实况的低电平档位：用户声 voice 分量 232-463 → 约 ×5/×20/×60 补偿 */
    private val GAINS = floatArrayOf(1f, 5f, 20f, 60f)

    suspend fun run(ctx: Context) = withContext(Dispatchers.IO) {
        val dir = File(ctx.filesDir, "chat-audio")
        val wavs = dir.listFiles { f -> f.name.contains("-user-") }
            ?.sortedByDescending { it.lastModified() }
            ?.take(4) ?: emptyList()
        if (wavs.isEmpty()) {
            AppLog.w(TAG, "跳过：无 user WAV 实验材料（chat-audio 目录空）")
            return@withContext
        }
        AppLog.i(TAG, "=== Silero 增益扫描（${wavs.size} 个真人 WAV × ${GAINS.size} 档） ===")
        val vad = SileroVad(ctx.assets)

        for (wav in wavs) {
            val pcm = readWavPcm(wav) ?: run {
                AppLog.w(TAG, "读取失败: ${wav.name}")
                return@withContext
            }
            AppLog.i(
                TAG,
                "WAV[${wav.name}] ${pcm.size / 16000.0}s " +
                    "peak=${pcm.maxOf { kotlin.math.abs(it.toInt()) }}",
            )
            for (g in GAINS) {
                vad.reset()
                var frames = 0
                var hit = 0
                var idx = 0
                val framesHeldBetween = 50
                while (idx + framesHeldBetween <= pcm.size) {
                    val chunk = ShortArray(framesHeldBetween)
                    for (i in chunk.indices) {
                        val v = (pcm[idx + i] * g).toInt().coerceIn(-32768, 32767)
                        chunk[i] = v.toShort()
                    }
                    idx += framesHeldBetween
                    frames++
                    if (vad.isSpeech(chunk)) hit++
                }
                AppLog.i(
                    TAG,
                    "GAIN×${g.toInt()}: 帧=$frames 触判=$hit (${if (frames == 0) 0 else hit * 100 / frames}%)",
                )
            }
        }
        AppLog.i(TAG, "=== 扫描完成：判读→哪个增益档把真声触判率拉起且噪声不恶升 ===")
    }

    /** WAV data chunk 解码（16bit PCM mono；复用 PetLoop.readWav16k 判据的口径） */
    private fun readWavPcm(f: File): ShortArray? = try {
        val bytes = f.readBytes()
        var pos = 12
        var off = -1
        var len = 0
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4, Charsets.US_ASCII)
            val size = (bytes[pos + 4].toInt() and 0xFF) or
                ((bytes[pos + 5].toInt() and 0xFF) shl 8) or
                ((bytes[pos + 6].toInt() and 0xFF) shl 16) or
                ((bytes[pos + 7].toInt() and 0xFF) shl 24)
            if (id == "data") { off = pos + 8; len = size; break }
            pos += 8 + size + (size and 1)
        }
        if (off <= 0) null
        else {
            val n = minOf(len, bytes.size - off) / 2
            ShortArray(n) { i ->
                val o = off + i * 2
                val v = (bytes[o].toInt() and 0xFF) or ((bytes[o + 1].toInt() and 0xFF) shl 8)
                v.toShort()
            }
        }
    } catch (e: Throwable) {
        AppLog.w(TAG, "WAV 解码失败 ${f.name}: code=${LogPrivacy.errorCode(e)}")
        null
    }
}
