package com.naoacrtoc.app.speech

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import androidx.core.content.ContextCompat
import com.naoacrtoc.core.speech.EnergyVad
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.sqrt

/**
 * VAD 时序诊断：验证「说完能否正确切分录音」。
 *
 * ## 实测现象
 * 连续两次会话的录音时长**恒定 19.88s**，恰好撞上 20s 硬上限。
 * 若 VAD 正常，用户说完后应提前结束。恒定值证明
 * **VAD 从未判定静音**，录音被强行截断到上限。
 *
 * ## 本探针做什么
 *
 * 录 20 秒，逐帧记录 EnergyVad 的判定，输出：
 *  - 判定为语音的帧占比
 *  - **连续静音段的最长长度**（关键：是否曾出现 ≥1500ms 的静音）
 *  - RMS 包络的时间线（人声 vs 底噪的实际分布）
 *
 * 判据：若「最长静音段」始终 < 1500ms，说明能量 VAD 在本机
 * 无法产生可用的静音段 —— 这正是录音无法切分的直接原因。
 */
object VadTiming {
    private const val TAG = "VadTiming"
    private const val SR = 16_000
    private const val FRAME = 320   // 20ms

    suspend fun run(activity: Activity) = withContext(Dispatchers.IO) {
        if (ContextCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.e(TAG, "无 RECORD_AUDIO 权限"); return@withContext
        }
        val minBuf = AudioRecord.getMinBufferSize(
            SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
        )
        val rec = AudioRecord(
            MediaRecorder.AudioSource.MIC, SR,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minBuf * 2, 16384),
        )
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            Log.e(TAG, "AudioRecord 未初始化"); rec.release(); return@withContext
        }
        rec.startRecording()
        Log.i(TAG, "录制 20 秒：前 3 秒请安静，之后可正常说话")

        val vad = EnergyVad()
        val flags = ArrayList<Boolean>(1000)
        val rmsList = ArrayList<Float>(1000)
        val buf = ShortArray(FRAME)
        val target = SR * 20
        var got = 0
        while (got < target) {
            val n = rec.read(buf, 0, FRAME)
            if (n <= 0) { if (n < 0) break; continue }
            var acc = 0.0
            for (i in 0 until n) acc += buf[i].toDouble() * buf[i].toDouble()
            rmsList.add(sqrt(acc / n).toFloat())
            flags.add(vad.isSpeech(buf.copyOf(n)))
            got += n
        }
        rec.stop(); rec.release()

        // 统计
        val speechFrames = flags.count { it }
        val speechPct = 100.0 * speechFrames / flags.size

        // 最长连续静音段（关键指标）
        var cur = 0
        var maxSilentMs = 0
        var maxAtFrame = -1
        flags.forEachIndexed { i, f ->
            if (!f) { cur += FRAME / (SR / 1000); if (cur > maxSilentMs) { maxSilentMs = cur; maxAtFrame = i } }
            else cur = 0
        }

        val sorted = rmsList.sorted()
        fun pct(p: Double) = sorted.getOrElse((sorted.size * p).toInt().coerceIn(0, sorted.size - 1)) { 0f }

        Log.i(TAG, "帧数=${flags.size} 判定为语音=$speechFrames (${"%.1f".format(speechPct)}%)")
        Log.i(TAG, "RMS 分位: p5=${"%.0f".format(pct(0.05))} p20=${"%.0f".format(pct(0.20))} " +
            "p50=${"%.0f".format(pct(0.50))} p80=${"%.0f".format(pct(0.80))} p95=${"%.0f".format(pct(0.95))}")
        Log.i(
            TAG,
            "**最长静音段 = ${maxSilentMs}ms**（位于第 $maxAtFrame 帧 / t=${maxAtFrame * FRAME / SR}s）",
        )

        // 时间线：每秒的语音帧占比
        val perSec = flags.chunked(SR / FRAME / 50)   // 每秒 50 帧
        val line = perSec.mapIndexed { i, sec ->
            if (sec.isEmpty()) "." else {
                val p = 100.0 * sec.count { it } / sec.size
                when {
                    p > 60 -> "#"      // 几乎全是语音
                    p > 20 -> "+"      // 有语音
                    else -> "."         // 基本静音
                }
            }
        }.joinToString("")
        Log.i(TAG, "每秒语音占比 (#=语音多 +=有语音 .=静音): $line")

        val verdict = when {
            maxSilentMs >= 1500 -> "PASS：VAD 能产生 ≥1500ms 静音段，录音可正常切分"
            maxSilentMs >= 800 -> "WARN：最长静音 ${maxSilentMs}ms < 1500ms，切分迟钝"
            else -> "FAIL：最长静音仅 ${maxSilentMs}ms —— VAD 判不出静音，录音必然跑满上限"
        }
        Log.i(TAG, "=== VADTIMING_DONE verdict=$verdict ===")
    }
}