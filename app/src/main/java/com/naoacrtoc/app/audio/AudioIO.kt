package com.naoacrtoc.app.audio

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import com.naoacrtoc.core.util.AppLog
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 麦克风采集。
 *
 * 格式固定 16kHz / 单声道 / 16bit（ASR 要求，见 VOICE.md 音频格式约定）。
 * 按帧输出，交给 VAD 判断语音起止。
 */
class MicCapture {

    private var record: AudioRecord? = null
    private val running = AtomicBoolean(false)
    var sampleRate = 16_000
        private set

    /** 帧大小：20ms @16k = 320 采样。这个粒度下 VAD 反应及时且开销可忽略 */
    var frameSize = 320
        private set

    val isRecording: Boolean get() = running.get()

    /**
     * 开始采集。每次调用 onFrame 一次（20ms 音频）。
     * @return 是否成功启动
     */
    @SuppressLint("MissingPermission")   // 权限由 PET 层申请并检查
    fun start(onFrame: (ShortArray) -> Unit): Boolean {
        if (running.get()) return true
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, CHANNEL_IN, ENCODING,
        )
        if (minBuf <= 0) {
            AppLog.e(TAG, "getMinBufferSize 失败: $minBuf")
            return false
        }
        val rec = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE, CHANNEL_IN, ENCODING, minBuf * 2,
            )
        } catch (e: SecurityException) {
            AppLog.e(TAG, "无 RECORD_AUDIO 权限", e)
            return false
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            AppLog.e(TAG, "AudioRecord 初始化失败")
            rec.release()
            return false
        }

        record = rec
        running.set(true)
        rec.startRecording()

        Thread({
            val buf = ShortArray(frameSize)
            while (running.get()) {
                val n = rec.read(buf, 0, frameSize)
                if (n > 0) {
                    // 必须复制：缓冲区会被下一帧覆盖
                    onFrame(if (n == frameSize) buf.copyOf() else buf.copyOf(n))
                } else if (n < 0) {
                    AppLog.w(TAG, "read 返回 $n，停止采集")
                    break
                }
            }
        }, "mic-capture").apply { priority = Thread.MAX_PRIORITY }.start()

        AppLog.i(TAG, "采集已启动 ${SAMPLE_RATE}Hz frame=${frameSize}")
        return true
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        runCatching {
            record?.stop()
            record?.release()
        }
        record = null
        AppLog.i(TAG, "采集已停止")
    }

    companion object {
        private const val TAG = "MicCapture"
        const val SAMPLE_RATE = 16_000
        const val CHANNEL_IN = AudioFormat.CHANNEL_IN_MONO
        const val ENCODING = AudioFormat.ENCODING_PCM_16BIT
    }
}

/**
 * 语音播放。
 *
 * 关键：**采样率必须按引擎实际返回值构造**（VITS 8k / Kokoro 24k），
 * 硬编码 16k 会变调（实测踩过）。
 *
 * `playStreaming` 支持分块喂入，配合 StreamingSynthesizer 实现边合成边播。
 */
class VoicePlayer {

    private var track: AudioTrack? = null
    private val playing = AtomicBoolean(false)

    val isPlaying: Boolean get() = playing.get()

    @SuppressLint("MissingPermission")
    fun play(pcm: ShortArray, sampleRate: Int) {
        if (pcm.isEmpty()) return
        stop()
        val bytes = pcm.size * 2
        val t = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setBufferSizeInBytes(maxOf(bytes * 2, 4096))
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()
        t.write(pcm, 0, pcm.size)
        t.play()
        track = t
        playing.set(true)
    }

    /**
     * 流式播放：创建轨道后可以多次 [append]，配合合成回调实现边合成边播。
     */
    @SuppressLint("MissingPermission")
    fun beginStream(sampleRate: Int): AudioTrack {
        stop()
        val t = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            // MODE_STREAM：缓冲区满时 write 阻塞，形成天然背压
            .setBufferSizeInBytes(64 * 1024)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        t.play()
        track = t
        playing.set(true)
        return t
    }

    fun stop() {
        if (!playing.getAndSet(false)) return
        runCatching {
            track?.stop()
            track?.release()
        }
        track = null
    }

    companion object {
        private const val TAG = "VoicePlayer"
    }
}