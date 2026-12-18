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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 麦克风 AudioSource 选型探针。
 *
 * 背景：闭环实测录到 5.12s 真实语音（peak=309, rms=15.7，VAD 触发 30 帧），
 * 但 sherpa ASR 返回**空结果**。信号在，识别不出 → 说明音频被劣化。
 *
 * 最可能原因：`VOICE_RECOGNITION` 这个 source 会施加很强的 AGC 与降噪，
 * 而 sherpa/sherpa-onnx 的 zipformer 期望的是相对干净的近场语音；
 * 过强的预处理反而破坏了声学特征。
 *
 * 本探针对比 3 种 source 的实测电平与 ASR 出字率：
 *   VOICE_RECOGNITION / MIC / CAMCORDER
 * 每种录同一句固定文本，直接送 ASR 看能否出字。
 *
 * 入口：`--ez srctest true`
 */
object SrcTest {
    private const val TAG = "SrcTest"
    private const val SR = 16_000

    suspend fun run(activity: Activity) = withContext(Dispatchers.IO) {
        if (ContextCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.e(TAG, "无 RECORD_AUDIO 权限"); return@withContext
        }
        val root = ModelPaths.root(activity)
        val asrDir = ModelPaths.asrDir(activity)

        val sources = listOf(
            "VOICE_RECOGNITION" to MediaRecorder.AudioSource.VOICE_RECOGNITION,
            "MIC" to MediaRecorder.AudioSource.MIC,
            "CAMCORDER" to MediaRecorder.AudioSource.CAMCORDER,
        )

        for ((name, src) in sources) {
            val minBuf = AudioRecord.getMinBufferSize(
                SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
            )
            val rec = try {
                AudioRecord(src, SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf * 2, 8192))
            } catch (e: Throwable) {
                Log.e(TAG, "$name 创建失败: code=${LogPrivacy.errorCode(e)}"); continue
            }
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                Log.e(TAG, "$name 未初始化"); rec.release(); continue
            }
            rec.startRecording()
            Log.i(TAG, "=== $name 开始录音（8 秒），请说话 ===")

            val frames = ArrayList<ShortArray>(128)
            val buf = ShortArray(320)
            var n = 0
            // 阻塞读满 8 秒（实测：循环里 delay(20) 会让 read 被饿死，
            // 8 秒只拿到 0.16s 音频 → ASR 必然空结果）
            val target = SR * 8
            while (frames.sumOf { it.size } < target) {
                val got = rec.read(buf, 0, 320)
                if (got > 0) frames.add(buf.copyOf(got)) else if (got < 0) break
            }
            rec.stop(); rec.release()

            val total = frames.sumOf { it.size }
            val pcm = ShortArray(total)
            var off = 0
            for (f in frames) { f.copyInto(pcm, off); off += f.size }
            var peak = 0
            var acc = 0.0
            for (v in pcm) { val a = kotlin.math.abs(v.toInt()); if (a > peak) peak = a; acc += v.toDouble() * v.toDouble() }
            val rms = kotlin.math.sqrt(acc / pcm.size)

            // 送 ASR
            val asr = SherpaAsrEngine()
            val text = try {
                asr.load(asrDir)
                asr.accept(pcm)
                asr.finish().trim()
            } catch (e: Throwable) {
                "ERR:${LogPrivacy.errorCode(e)}"
            } finally {
                asr.close()
            }

            // 留档，便于事后用离线工具复核
            runCatching {
                val out = File(root, "inject/src-$name.wav")
                out.parentFile?.mkdirs()
                out.writeBytes(wavPcm16(pcm, SR))
            }

            Log.i(
                TAG,
                "$name ${"%.2f".format(total / SR.toDouble())}s peak=$peak rms=${"%.1f".format(rms)} → ASR ${LogPrivacy.textMeta(text)}",
            )
        }
        Log.i(TAG, "=== SRCTEST_DONE ===")
    }

    private fun wavPcm16(pcm: ShortArray, sampleRate: Int): ByteArray {
        val dataLen = pcm.size * 2
        val bb = java.nio.ByteBuffer.allocate(44 + dataLen).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        bb.put("RIFF".toByteArray(Charsets.US_ASCII)); bb.putInt(36 + dataLen)
        bb.put("WAVEfmt ".toByteArray(Charsets.US_ASCII)); bb.putInt(16)
        bb.putShort(1); bb.putShort(1); bb.putInt(sampleRate)
        bb.putInt(sampleRate * 2); bb.putShort(2); bb.putShort(16)
        bb.put("data".toByteArray(Charsets.US_ASCII)); bb.putInt(dataLen)
        pcm.forEach { bb.putShort(it) }
        return bb.array()
    }
}