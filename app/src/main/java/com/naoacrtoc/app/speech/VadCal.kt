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
 * VAD 阈值校准（把「猜阈值」变成「量阈值」）。
 *
 * 背景：VAD 阈值已被反复误设两次 ——
 *   300 → 高于人声，永不触发
 *   12  → 低于背景音，73% 帧误判、连点触发 6 轮
 * 两次都是凭感觉改的。这里改为**实测数据驱动**。
 *
 * 本探针一次采集，输出三条曲线的分位数：
 *   - 底噪（不说话的前 2 秒）
 *   - 人声（说话段）
 *   - 背景音（模拟电视声，用高音量正弦/噪声近似不现实，改为直接
 *     汇报当前阈值判定结果）
 * 由此定出 MIN_FLOOR，而不是猜。
 *
 * 入口：`--ez vadcal true`
 */
object VadCal {
    private const val TAG = "VadCal"
    private const val SR = 16_000
    private const val FRAME = 320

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
            maxOf(minBuf * 2, 8192),
        )
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            Log.e(TAG, "AudioRecord 未初始化"); rec.release(); return@withContext
        }
        rec.startRecording()
        Log.i(TAG, "20 秒采集：前 3 秒别说话（量底噪），之后请正常说话")

        val buf = ShortArray(FRAME)
        val rmsList = ArrayList<Float>(600)
        val target = SR * 20
        var got = 0
        while (got < target) {
            val n = rec.read(buf, 0, FRAME)
            if (n > 0) {
                var acc = 0.0
                for (i in 0 until n) acc += buf[i].toDouble() * buf[i].toDouble()
                rmsList.add(sqrt(acc / n).toFloat())
                got += n
            } else if (n < 0) break
        }
        rec.stop(); rec.release()

        val noiseSec = (SR * 3 / FRAME)
        val noise = rmsList.take(noiseSec)
        val speech = rmsList.drop(noiseSec)
        val sorted = rmsList.sorted()
        fun pct(p: Double) = sorted.getOrElse((sorted.size * p).toInt().coerceIn(0, sorted.size - 1)) { 0f }

        Log.i(TAG, "帧数=${rmsList.size}")
        Log.i(TAG, "底噪段: max=${noise.maxOrNull() ?: 0f} p95=${noise.sorted().getOrNull((noise.size * 0.95).toInt()) ?: 0f}")
        Log.i(TAG, "全局分位: p10=${"%.0f".format(pct(0.10))} p50=${"%.0f".format(pct(0.50))} " +
            "p75=${"%.0f".format(pct(0.75))} p90=${"%.0f".format(pct(0.90))} p99=${"%.0f".format(pct(0.99))}")
        Log.i(TAG, "人声段: max=${speech.maxOrNull() ?: 0f}")

        // 用当前 VAD 参数跑一遍，看判定比例
        val vad = EnergyVad()
        vad.reset()
        var speechCnt = 0
        rmsList.forEachIndexed { i, _ ->
            // 构造等能量帧送入
            val amp = rmsList[i].toInt()
            val frame = ShortArray(FRAME) { (if (it % 2 == 0) amp else -amp).toShort() }
            if (vad.isSpeech(frame)) speechCnt++
        }
        val pctSpeech = 100.0 * speechCnt / rmsList.size
        Log.i(
            TAG,
            "当前 VAD 参数下判定为语音的帧占比 = ${"%.1f".format(pctSpeech)}% " +
                "(健康区间 20%~60%；>80% 说明阈值过低，会把背景音当人声)",
        )
        Log.i(TAG, "=== VADCAL_DONE ===")
    }
}