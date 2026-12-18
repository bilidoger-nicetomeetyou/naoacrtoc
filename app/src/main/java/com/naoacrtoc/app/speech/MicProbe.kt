package com.naoacrtoc.app.speech

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import com.naoacrtoc.core.util.LogPrivacy
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay

/**
 * 麦克风信号实测探针。
 *
 * 背景：闭环跑到了录音阶段，但 VAD 报 `sawSpeech=false`（745 帧全是静音）。
 * 两种可能，行为完全不同：
 *  A. 麦克风根本没声音（权限/占用/AudioRecord 配置错误）→ 通道问题
 *  B. 有声音但能量低于阈值（VAD 参数问题）→ 算法问题
 *
 * 本探针直接打印 RMS 分布，把两种可能区分开：
 *  - 全部接近 0 → A
 *  - 有明显波动但都低于 MIN_FLOOR(300) → B
 *
 * 入口：`--ez micprobe true`
 */
object MicProbe {
    private const val TAG = "MicProbe"
    private const val SR = 16_000
    private const val FRAME = 320

    suspend fun run(activity: Activity) {
        val granted = ContextCompat.checkSelfPermission(
            activity, Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        Log.i(TAG, "RECORD_AUDIO 已授权=$granted")

        val minBuf = AudioRecord.getMinBufferSize(SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        Log.i(TAG, "getMinBufferSize=$minBuf")

        val rec = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf * 2, FRAME * 4),
            )
        } catch (e: Throwable) {
            Log.e(TAG, "AudioRecord 创建失败: code=${LogPrivacy.errorCode(e)}")
            return
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            Log.e(TAG, "AudioRecord 未初始化（state=${rec.state}）")
            rec.release(); return
        }

        rec.startRecording()
        Log.i(TAG, "开始采集 40 秒，请说话…")
        val buf = ShortArray(FRAME)
        var n = 0
        var maxRms = 0f
        var sumRms = 0.0
        var frames = 0
        // 阻塞读取，按累计采样数计 40 秒。
        // 循环里 delay(20) 会饿死 read（实测 40 秒只拿到 0.16s）。
        val target = SR * 40
        var collected = 0
        while (collected < target) {
            val got = rec.read(buf, 0, FRAME)
            if (got > 0) {
                var acc = 0.0
                for (i in 0 until got) acc += buf[i].toDouble() * buf[i].toDouble()
                val rms = kotlin.math.sqrt(acc / got).toFloat()
                maxRms = maxOf(maxRms, rms)
                sumRms += rms
                frames++
                collected += got
                if (frames % 50 == 0) {
                    Log.i(TAG, "  t=${collected / SR}s RMS=${"%.1f".format(rms)} (max=${"%.1f".format(maxRms)})")
                }
            } else if (got < 0) {
                Log.w(TAG, "read=$got，停止"); break
            }
        }
        rec.stop(); rec.release()
        val avg = if (frames > 0) sumRms / frames else 0.0
        Log.i(
            TAG,
            "=== MICPROBE_DONE avgRMS=${"%.1f".format(avg)} maxRMS=${"%.1f".format(maxRms)} " +
                "VAD阈值=300 verdict=${verdict(maxRms)} ===",
        )
    }

    private fun verdict(maxRms: Float) = when {
        maxRms < 10f -> "静音/无信号 —— 通道问题（权限、占用或 AudioSource 不对）"
        maxRms < 300f -> "有信号但低于 VAD MIN_FLOOR(300) —— VAD 参数问题"
        else -> "信号充足，VAD 应能触发"
    }
}