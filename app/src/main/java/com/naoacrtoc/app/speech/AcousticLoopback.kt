package com.naoacrtoc.app.speech

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.util.Log
import androidx.core.content.ContextCompat
import com.naoacrtoc.core.util.AppLog
import com.naoacrtoc.core.util.LogPrivacy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * 声学回环测试（loopback）：手机自己播合成语音，麦克风录回来，再送 ASR。
 *
 * ## 为什么需要这个探针
 *
 * 现状：TTS 合成音频 → ASR **成功**；真实麦克风音频 → ASR **一律返回空**。
 * 但「真人说话」这个测试条件不可控：无法保证说话的音量、时机、时长，
 * 于是无法区分下面三种情况：
 *
 *   A. ASR 对真实录音不работает（模型/特征/配置问题）
 *   B. 麦克风根本没采到人声（拾音/权限/AudioSource 问题）
 *   C. 采到了，但电平/时长不够（采集参数问题）
 *
 * 回环测试把 A/B/C 一次性分开：
 *   播放的内容**完全已知**（就是 TTS 刚合成的文本），
 *   所以只要 ASR 能识别出这句话，就证明「麦克风 → ASR」整条声学链路是通的，
 *   问题只在真人说话的采集条件；识别不出，则问题在设备侧或 ASR 侧。
 *
 * ## 实现要点
 *
 * 用 `AudioSource.MIC`（未处理）而非 `VOICE_RECOGNITION`：
 * 后者会启用 AEC（声学回声消除），在我们**故意**用扬声器播放时
 * AEC 会把播出的声音当成回声消掉，导致录到静音 —— 那不是缺陷而是设计。
 *
 * 入口：`--ez loopback true [--es say 你好]`
 */
object AcousticLoopback {
    private const val TAG = "Loopback"
    private const val SR = 16_000

    suspend fun run(activity: Activity, say: String = "你好你叫什么名字") =
        withContext(Dispatchers.IO) {
            if (ContextCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED
            ) {
                Log.e(TAG, "无 RECORD_AUDIO 权限")
                return@withContext
            }
            val root = ModelPaths.root(activity)
            val ttsDir = File_(root, "tts/vits-aishell3")
            val asrDir = ModelPaths.asrDir(activity)

            // 1) 合成要播放的语音（TTS 8k → 升采样到 16k）
            val tts = SherpaVitsTtsEngine()
            var playback: ShortArray
            try {
                tts.load(ttsDir)
                val raw = tts.synthesize(say, null)
                if (raw.isEmpty()) {
                    Log.e(TAG, "TTS 合成失败，无法回环")
                    tts.close(); return@withContext
                }
                playback = upsample(raw, SherpaVitsTtsEngine.SAMPLE_RATE, SR)
            } finally {
                tts.close()
            }
            AppLog.i(
                TAG,
                "将播放: ${LogPrivacy.textMeta(say)} ${"%.2f".format(playback.size / SR.toDouble())}s " +
                    "peak=${peakOf(playback)} rms=${"%.1f".format(rmsOf(playback))}",
            )

            // 2) 同时录音（用 MIC，不启用 AEC）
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

            val recording = java.util.concurrent.atomic.AtomicBoolean(true)
            val collected = ArrayList<ShortArray>(256)
            val recThread = Thread({
                val buf = ShortArray(1600)   // 100ms
                rec.startRecording()
                while (recording.get()) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n > 0) collected.add(buf.copyOf(n)) else if (n < 0) break
                }
            }, "loopback-rec")
            recThread.start()

            // 3) 等录音线程起稳，再播放（避免把启动抖动录进来）
            Thread.sleep(300)
            // 改用**生产播放栈**（VoicePlayer 流式 writes，与 ConversationEngine
            // 完全相同的 AudioTrack 构建/写入方式）。这样回环测出的是
            // 「生产路径是否物理发声」，而不是探针自建路径。
            val vp = com.naoacrtoc.app.audio.VoicePlayer()
            vp.requestFocus(activity)
            // 走 STATIC（player.play）路径，验证 ConversationEngine 兜底重播的发声表现
            vp.play(playback, SR)
            Thread.sleep(playback.size * 1000L / SR + 600)   // 播完 + 尾巴

            recording.set(false)
            recThread.join(2000)
            runCatching { rec.stop(); rec.release() }
            vp.stop()
            vp.releaseFocus(activity)

            val total = collected.sumOf { it.size }
            val pcm = ShortArray(total)
            var off = 0
            for (f in collected) { f.copyInto(pcm, off); off += f.size }

            AppLog.i(
                TAG,
                "录到 ${"%.2f".format(total / SR.toDouble())}s peak=${peakOf(pcm)} " +
                    "rms=${"%.1f".format(rmsOf(pcm))}（播放源 peak=${peakOf(playback)}）",
            )

            // 3.5) 落盘，便于离线复算与做弱信号仿真实验
            runCatching {
                val out = java.io.File(root, "inject/loopback.wav")
                out.parentFile?.mkdirs()
                out.writeBytes(wavPcm16(pcm, SR))
                AppLog.i(TAG, "已保存 ${out.name}")
            }

            // 3.8) 用生产 VAD 切分，验证「切出的片段能否被识别」
            //      生产 = SileroVad（R-16 起替换 EnergyVad）：逐 32ms 窗
            //      acceptWaveform 统计 isSpeechDetected 置位时长。
            //      EnergyVad 保留计数作对照（体现能量法在故事音环境的误触率差异）。
            val silero = runCatching {
                com.naoacrtoc.app.speech.SileroVad(activity.assets)
            }.getOrNull()
            val energy = com.naoacrtoc.core.speech.EnergyVad()
            var sileroFrames = 0
            var energyFrames = 0
            var i = 0
            while (i + 320 <= pcm.size) {
                val fr = pcm.copyOfRange(i, i + 320)
                if (silero?.isSpeech(fr) == true) sileroFrames++
                if (energy.isSpeech(fr)) energyFrames++
                i += 320
            }
            AppLog.i(
                TAG,
                "VAD 切分: Silero=${sileroFrames}/${pcm.size / 320} 帧置位，" +
                    "Energy=${energyFrames} 帧判语音 (共 ${pcm.size / 320} 帧)",
            )
            silero?.release()

            // 4) 送 ASR
            val asr = SherpaAsrEngine()
            val heard = try {
                asr.load(asrDir)
                asr.accept(pcm)
                asr.finish().trim()
            } catch (e: Throwable) {
                "ERR:${LogPrivacy.errorCode(e)}"
            } finally {
                asr.close()
            }

            // 5) 判定
            val ok = heard.isNotEmpty() && !heard.startsWith("ERR")
            AppLog.i(TAG, "ASR 识别: ${LogPrivacy.textMeta(heard)}")
            AppLog.i(TAG, "期望内容: ${LogPrivacy.textMeta(say)}")
            AppLog.i(
                TAG,
                if (ok) {
                    "=== LOOPBACK_DONE verdict=PASS：麦克风→ASR 链路通，问题在真人采集条件 ==="
                } else {
                    "=== LOOPBACK_DONE verdict=FAIL：ASR 对真实录音不识别，问题在设备或 ASR 侧 ==="
                },
            )
        }

    private fun peakOf(p: ShortArray): Int {
        var m = 0
        for (v in p) { val a = abs(v.toInt()); if (a > m) m = a }
        return m
    }

    private fun rmsOf(p: ShortArray): Double {
        if (p.isEmpty()) return 0.0
        var acc = 0.0
        for (v in p) acc += v.toDouble() * v.toDouble()
        return kotlin.math.sqrt(acc / p.size)
    }

    /** 升采样 8k→16k（步长 0.5） */
    private fun upsample(input: ShortArray, srcSr: Int, dstSr: Int): ShortArray {
        if (srcSr == dstSr) return input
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

    /** 避免与 SpeechSelfTest 的 File() 辅助冲突 */
    private fun File_(root: java.io.File, rel: String) = java.io.File(root, rel)
}