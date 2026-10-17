package com.naoacrtoc.app.speech

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 真实麦克风录音采集（供闭环验证消费）。
 *
 * ## 为什么需要这一步
 *
 * 之前用「点击宠物 → 同时说话」验证闭环，存在**时机耦合**：
 * adb 触发点击的时刻是固定的，无法保证与真人说话的时机重叠。
 * 空结果因此无法区分两种情况：
 *  - ASR 不行
 *  - 根本没录到人声（时机没对上）
 *
 * 拆成两步就无歧义了：
 *  1. `MicRecord` 录一段**真实麦克风**音频落盘（--ez micrecord true）
 *  2. `PetLoop` 用这段音频跑完整条链路（--ez petloop true --es wav <路径>）
 *
 * 两步之间录音文件稳定可复现，因此空结果一定意味着 ASR/链路问题，
 * 而不是「刚才那几秒没人说话」。
 *
 * 入口：`--ez micrecord true [--ei sec 10] [--es name my-voice]`
 */
object MicRecord {
    private const val TAG = "MicRecord"
    private const val SR = 16_000

    suspend fun run(
        activity: Activity,
        seconds: Int = 10,
        name: String = "mic",
    ) = withContext(Dispatchers.IO) {
        if (ContextCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.e(TAG, "无 RECORD_AUDIO 权限"); return@withContext
        }

        val minBuf = AudioRecord.getMinBufferSize(
            SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
        )
        // 用 MIC 而非 VOICE_RECOGNITION：实测后者 rms 仅 27（AGC 压得太狠），
        // MIC 为 570，包络更完整，对 zipformer 更友好（ADR-013 依据）
        val rec = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minBuf * 2, 8192),
        )
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            Log.e(TAG, "AudioRecord 未初始化"); rec.release(); return@withContext
        }

        rec.startRecording()
        Log.i(TAG, "录音 ${seconds}s 开始，请说话！")

        // 阻塞读取直到采满（循环里加 delay 会饿死 read，实测 8s 只拿到 0.16s）
        val frames = ArrayList<ShortArray>(256)
        val buf = ShortArray(320)
        val target = SR * seconds
        var collected = 0
        while (collected < target) {
            val got = rec.read(buf, 0, 320)
            if (got > 0) {
                frames.add(buf.copyOf(got)); collected += got
            } else if (got < 0) {
                Log.w(TAG, "read=$got 中止"); break
            }
        }
        rec.stop(); rec.release()

        val pcm = ShortArray(collected)
        var off = 0
        for (f in frames) { f.copyInto(pcm, off); off += f.size }

        var peak = 0
        var acc = 0.0
        for (v in pcm) { val a = kotlin.math.abs(v.toInt()); if (a > peak) peak = a; acc += v.toDouble() * v.toDouble() }
        val rms = kotlin.math.sqrt(acc / pcm.size)

        val root = SpeechSelfTest.root(activity)
        val out = File(root, "inject/$name.wav")
        out.parentFile?.mkdirs()
        out.writeBytes(wavPcm16(pcm, SR))

        Log.i(
            TAG,
            "=== MICRECORD_DONE path=${out.absolutePath} dur=${"%.2f".format(collected / SR.toDouble())}s " +
                "peak=$peak rms=${"%.1f".format(rms)} ===",
        )
        Log.i(TAG, "下一步：adb shell am start -n com.naoacrtoc.app/.MainActivity --ez petloop true --es wav $name")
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