package com.naoacrtoc.app.speech

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import androidx.core.content.ContextCompat
import com.naoacrtoc.core.util.AppLog
import com.naoacrtoc.core.util.LogPrivacy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs

/**
 * VAD A/B 探针（R-16 取证用，仅 Debug）。
 *
 * ## 测什么
 *
 * 用户环境（另一设备持续放故事）下，能量 VAD 把故事音当语音。
 * 本探针在全真环境里分段取证：
 *
 *   Phase A（0–5.5s）：仅环境（故事音 + 底噪）
 *   Phase B（5.5s– ）：扬声器播放 **已知** TTS 句子（合成语音 = 受控人声）
 *   Phase C（播完后）：环境
 *
 * 对同一段录音跑三套判别：
 *   1. EnergyVad（生产现行）
 *   2. Silero compute() 概率时间线（滯回前后各阈值都打出来）
 *   3. Silero 分段 API（acceptWaveform/front）作为官方语义参考
 *
 * 判 PASS 的关键指标（生产目标）：
 *   Phase A 的 Silero 语音占比要**显著低于** EnergyVad（噪声不误触发）；
 *   Phase B Silero 必须高概率覆盖（合成人声不能漏）。
 *
 * 顺带验证模型文件完整性：onnxruntime 加载失败会直接抛异常。
 *
 * 入口：`--ez vadab true [--es say 你好你叫什么名字]`
 */
object VadProbe {
    private const val TAG = "VadProbe"
    private const val SR = 16_000
    private const val PHASE_A_MS = 5_500L

    suspend fun run(activity: Activity, say: String = "你好你叫什么名字") =
        withContext(Dispatchers.IO) {
            if (ContextCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED
            ) {
                Log.e(TAG, "无 RECORD_AUDIO 权限")
                return@withContext
            }

            // ---------- 1) 合成受控语音（ADR-019：VITS 打包退役——激励面改吃外部注入件） ----------
            // 资产判据失格即显式退出（探针 FAIL 口径）：vadab 现须喂 inject/*.wav
            //（fetch-inject.sh canonical / micrecord 产物），自播自_RECORD 合成链随档退役。
            val root = ModelPaths.root(activity)
            val ttsDir = File(root, "tts/vits-aishell3")
            if (!File(ttsDir, "model.onnx").isFile) {
                Log.e(TAG, "VAD 激励退役（ADR-019：VITS 打包面已删）——请喂 canonical/micrecord wav 后重跑")
                return@withContext
            }
            var playback: ShortArray? = null
            try {
                val tts = SherpaVitsTtsEngine()
                try {
                    tts.load(ttsDir)
                    val raw = tts.synthesize(say, null)
                    if (raw.isNotEmpty()) {
                        playback = upsample(raw, SherpaVitsTtsEngine.SAMPLE_RATE, SR)
                    }
                } finally {
                    tts.close()
                }
            } catch (e: Throwable) {
                Log.e(TAG, "TTS 合成失败: code=${LogPrivacy.errorCode(e)}")
            }
            if (playback == null) return@withContext
            AppLog.i(TAG, "受控语音就绪: ${playback.size / SR.toDouble()}s peak=${peakOf(playback)}")

            // ---------- 2) 录音线程（MIC 全程） ----------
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
            val collected = ArrayList<ShortArray>(512)
            val recThread = Thread({
                val buf = ShortArray(1600) // 100ms
                rec.startRecording()
                while (recording.get()) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n > 0) collected.add(buf.copyOf(n)) else if (n < 0) break
                }
            }, "vadab-rec")
            recThread.start()

            // ---------- 3) 分段时间线 ----------
            Thread.sleep(300) // 录音起稳
            val t0 = System.currentTimeMillis()
            Thread.sleep(PHASE_A_MS - 300) // Phase A：故事音环境
            val tPlay = System.currentTimeMillis() - t0

            val vp = com.naoacrtoc.app.audio.VoicePlayer()
            vp.requestFocus(activity)
            vp.play(playback, SR)          // STATIC 生产路径
            val playDur = playback.size * 1000L / SR
            Thread.sleep(playDur)          // Phase B：受控人声
            val tPlayEnd = System.currentTimeMillis() - t0
            Thread.sleep(2_500)            // Phase C：回环境
            vp.stop()
            vp.releaseFocus(activity)

            recording.set(false)
            recThread.join(2000)
            runCatching { rec.stop(); rec.release() }

            val total = collected.sumOf { it.size }
            val pcm = ShortArray(total)
            var off = 0
            for (f in collected) { f.copyInto(pcm, off); off += f.size }
            AppLog.i(TAG, "录音 ${"%.2f".format(pcm.size / SR.toDouble())}s peak=${peakOf(pcm)}")

            // 落盘便于离线复算
            runCatching {
                val out = File(root, "inject/vadab.wav")
                out.parentFile?.mkdirs()
                out.writeBytes(
                    java.nio.ByteBuffer.allocate(total * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                        .also { bb -> for (v in pcm) bb.putShort(v) }.array(),
                )
                AppLog.i(TAG, "已保存 ${out.name}")
            }
            // 同步产出 replay fixture（tPlay..tPlayEnd 的受控人声段）：
            // DebugReplayReceiver 重放它，声学上等价「用户开口」。
            runCatching {
                val totalMsInt = (pcm.size * 1000L / SR).toInt()
                val a = (tPlay - 200).coerceAtLeast(0L)        // 提前兜录 VAD 上升沿
                val b = (tPlayEnd + 300).coerceIn(a, totalMsInt.toLong())
                val i0 = (a * SR / 1000).toInt().coerceAtMost(pcm.size)
                val i1 = (b * SR / 1000).toInt().coerceAtMost(pcm.size)
                if (i1 > i0) {
                    val out2 = File(root, "inject/loopback.wav")
                    out2.parentFile?.mkdirs()
                    out2.writeBytes(wav16(pcm, i0, i1))
                    AppLog.i(TAG, "已保存 loopback fixture ${out2.name}")
                }
            }

            // ---------- 4) 三套判别 A/B ----------
            val phaseA = "[$tPlay/0–${tPlay}ms 环境故事]"
            val phaseB = "[$tPlay–${tPlayEnd}ms 受控TTS]"
            val totalMs = pcm.size * 1000L / SR
            AppLog.i(TAG, "时间线: A=$tPlay ms, B=..$tPlayEnd ms, 全长=$totalMs ms")

            analysisEnergy(pcm)
            analysisSileroCompute(activity, pcm, tPlay, tPlayEnd)
            analysisSileroSegments(activity, pcm)

            AppLog.i(TAG, "=== VADAB_DONE A=$tPlay B=$tPlayEnd 总长=$totalMs ${phaseA}${phaseB} ===")
        }

    /** 能量 VAD（生产现行）：逐 20ms 帧判布尔 */
    private fun analysisEnergy(pcm: ShortArray) {
        val vad = com.naoacrtoc.core.speech.EnergyVad()
        var i = 0
        val timeline = StringBuilder()
        var speechFrames = 0
        var frames = 0
        while (i + 320 <= pcm.size) {
            frames++
            if (vad.isSpeech(pcm.copyOfRange(i, i + 320))) {
                speechFrames++
                timeline.append('#')
            } else timeline.append('.')
            i += 320
        }
        AppLog.i(TAG, "[Energy] 语音帧=$speechFrames/$frames = ${pct(speechFrames, frames)}")
        AppLog.i(TAG, "[Energy] 时间线(1帧=20ms): $timeline")
    }

    /** Silero compute()：逐 32ms 窗概率 + 生产同款滞回状态机 */
    private fun analysisSileroCompute(
        activity: Activity,
        pcm: ShortArray,
        tPlayMs: Long,
        tPlayEndMs: Long,
    ) {
        // 直接实例化官方封装（同时验证模型文件完整性）
        val sv = try {
            com.k2fsa.sherpa.onnx.Vad(
                activity.assets,
                com.k2fsa.sherpa.onnx.VadModelConfig(
                    sileroVadModelConfig = com.k2fsa.sherpa.onnx.SileroVadModelConfig(
                        model = SileroVad.DEFAULT_MODEL_PATH,
                    ),
                    sampleRate = 16_000,
                    numThreads = 1,
                ),
            )
        } catch (e: Throwable) {
            AppLog.e(TAG, "!!! Silero 模型加载失败: code=${LogPrivacy.errorCode(e)}")
            AppLog.i(TAG, "=== VADAB verdict=MODEL_FAIL ===")
            return
        }
        AppLog.i(TAG, "Silero 模型加载 OK（文件完整性证实）")

        val probs = ArrayList<Float>(pcm.size / 320)
        var i = 0
        val win = FloatArray(SileroVad.SILERO_WINDOW)
        var fill = 0
        while (i < pcm.size) {
            val n = minOf(SileroVad.SILERO_WINDOW - fill, pcm.size - i)
            for (k in 0 until n) win[fill + k] = pcm[i + k] / 32768f
            fill += n
            i += n
            if (fill == SileroVad.SILERO_WINDOW) {
                fill = 0
                probs.add(sv.compute(win.copyOf()))
            }
        }
        // 统计
        val phaseProbs: (Long, Long) -> List<Float> = { a, b ->
            val from = (a / 32).toInt().coerceIn(0, probs.size)
            val to = (b / 32).toInt().coerceIn(0, probs.size)
            if (to <= from) listOf() else probs.subList(from, to)
        }
        for ((name, a, b) in listOf(
            Triple("A环境", 0L, tPlayMs),
            Triple("B人声", tPlayMs, tPlayEndMs),
            Triple("C尾", tPlayEndMs, pcm.size * 1000L / SR),
        )) {
            val ps = phaseProbs(a, b)
            if (ps.isEmpty()) continue
            val sorted = ps.sorted()
            val p = { q: Double -> sorted[((sorted.size - 1) * q / 100.0).toInt()] }
            AppLog.i(
                TAG,
                "[SileroProb 滞回状态机] $name 窗数=${ps.size} p5=${"%.2f".format(p(5.0))} " +
                    "p50=${"%.2f".format(p(50.0))} p95=${"%.2f".format(p(95.0))} " +
                    "over0.55=${pct(ps.count { it >= 0.55f }, ps.size)} " +
                    "over0.35=${pct(ps.count { it >= 0.35f }, ps.size)}",
            )
        }
        // 压缩时间线（1 字符 = 320ms）：'@'>0.55 '~'0.35–0.55 '.'<0.35
        val tl = StringBuilder()
        var k = 0
        while (k < probs.size) {
            val bucket = probs.subList(k, minOf(k + 10, probs.size))
            val maxP = bucket.max()
            tl.append(if (maxP >= 0.55f) '@' else if (maxP >= 0.35f) '~' else '.')
            k += 10
        }
        AppLog.i(TAG, "[SileroProb] 概率时间线(1字=320ms): $tl")

        // 滞回状态机（生产逻辑）下的各相位「语音态占比」
        for ((name, a, b) in listOf(
            Triple("A环境", 0L, tPlayMs),
            Triple("B人声", tPlayMs, tPlayEndMs),
        )) {
            val from = (a / 32).toInt().coerceIn(0, probs.size)
            val to = (b / 32).toInt().coerceIn(0, probs.size)
            var active = false
            var activeCount = 0
            for (idx in from until to) {
                val pr = probs[idx]
                if (!active && pr >= 0.55f) active = true
                else if (active && pr <= 0.45f) active = false
                if (active) activeCount++
            }
            val n = (to - from).coerceAtLeast(1)
            AppLog.i(TAG, "[Silero滞后] $name 语音态占比 ${pct(activeCount, n)}")
        }
        sv.release()
    }

    /** Silero 分段 API（官方语义参考） */
    private fun analysisSileroSegments(activity: Activity, pcm: ShortArray) {
        try {
            // 生产候选参数：threshold=0.75（远场故事音 p95=0.64~0.92，偶发尖峰需被
            // minSpeechDuration 拦截）；min_speech 0.3s 滤短促尖峰；
            // min_silence 0.5s 决定「说完」灵敏度
            val cfg = com.k2fsa.sherpa.onnx.VadModelConfig(
                sileroVadModelConfig = com.k2fsa.sherpa.onnx.SileroVadModelConfig(
                    model = SileroVad.DEFAULT_MODEL_PATH,
                    threshold = 0.75f,
                    minSpeechDuration = 0.3f,
                    minSilenceDuration = 0.5f,
                    windowSize = 512,
                ),
                sampleRate = 16_000,
            )
            val sv = com.k2fsa.sherpa.onnx.Vad(activity.assets, cfg)
            var i = 0
            val buf = FloatArray(512)
            var fill = 0
            val detTimeline = StringBuilder()
            while (i < pcm.size) {
                val n = minOf(512 - fill, pcm.size - i)
                for (k in 0 until n) buf[fill + k] = pcm[i + k] / 32768f
                fill += n
                i += n
                if (fill == 512) {
                    fill = 0
                    val before = sv.isSpeechDetected()
                    sv.acceptWaveform(buf.copyOf())
                    if (sv.isSpeechDetected()) detTimeline.append('@') else detTimeline.append('.')
                }
            }
            sv.flush()
            // isSpeechDetected 转变点（每字符=32ms）
            val flips = StringBuilder()
            var last = detTimeline[0]
            for ((idx, c) in detTimeline.withIndex()) {
                if (c != last) { flips.append("${idx * 32}ms→"); last = c }
            }
            AppLog.i(TAG, "[SileroDet@0.75] 时间线(1字=32ms): $detTimeline")
            AppLog.i(TAG, "[SileroDet@0.75] 转变点: $flips")
            val segs = ArrayList<String>()
            while (!sv.empty()) {
                val s = sv.front()
                segs.add("${s.start / 16000.0}s+${s.samples.size / 16000.0}s")
                sv.pop()
            }
            AppLog.i(TAG, "[SileroSeg@0.75] 段数=${segs.size} 边界=$segs")
            sv.release()
        } catch (e: Throwable) {
            AppLog.e(TAG, "[SileroSeg] 异常: code=${LogPrivacy.errorCode(e)}")
        }
    }

    private fun pct(a: Int, b: Int): String = "${"%.1f".format(a * 100.0 / b.coerceAtLeast(1))}%"

    /** 升采样 8k→16k（与 AcousticLoopback 一致） */
    private fun upsample(src: ShortArray, from: Int, to: Int): ShortArray {
        val out = ShortArray(src.size * (to / from))
        for (i in out.indices) {
            val x = i.toDouble() * from / to
            val i0 = x.toInt().coerceIn(0, src.size - 1)
            val i1 = (i0 + 1).coerceIn(0, src.size - 1)
            val frac = (x - i0).toFloat()
            out[i] = ((src[i0] * (1 - frac) + src[i1] * frac)).toInt().toShort()
        }
        return out
    }

    /** 标准 44 字节 WAV 头（16kHz/mono/16bit）+ [i0,i1) 样本段——replayWav 读取端期待此布局 */
    private fun wav16(pcm: ShortArray, i0: Int, i1: Int): ByteArray {
        val n = i1 - i0
        val body = ByteArray(n * 2)
        java.nio.ByteBuffer.wrap(body).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            .asShortBuffer().put(pcm, i0, n)
        val dataLen = n * 2
        val h = java.io.ByteArrayOutputStream(44)
        fun s16(v: Int) { h.write(v and 0xFF); h.write((v shr 8) and 0xFF) }
        fun s32(v: Int) { s16(v and 0xFFFF); s16((v shr 16) and 0xFFFF) }
        h.write("RIFF".toByteArray(Charsets.US_ASCII)); s32(36 + dataLen)
        h.write("WAVE".toByteArray(Charsets.US_ASCII))
        h.write("fmt ".toByteArray(Charsets.US_ASCII)); s32(16); s16(1); s16(1)
        s32(SR); s32(SR * 2); s16(2); s16(16)
        h.write("data".toByteArray(Charsets.US_ASCII)); s32(dataLen)
        return h.toByteArray() + body
    }

    private fun peakOf(p: ShortArray): Int {
        var m = 0
        for (v in p) { val a = abs(v.toInt()); if (a > m) m = a }
        return m
    }

    /**
     * Debug 探针：把 root/<name> 的 16kHz PCM wav 重放到外放。
     *
     * 「但启动不发送」——
     * 用途：配合点击宠物开启会话（监听中），随后重放真实人声录音，
     * 声学上与「用户开口说话」完全等价，可无人值守地验证
     * 「录音 → Silero → ASR → LLM → TTS → 播放」全生产链。
     */
    suspend fun replayWav(context: android.content.Context, name: String) {
        val f = File(context.filesDir, "models/$name")
        if (!f.exists()) {
            Log.e(TAG, "replayWav: ${f.name} 不存在（先跑一次 vadab 或 loopback）")
            return
        }
        val bytes = f.readBytes()
        if (bytes.size < 44) { Log.e(TAG, "replayWav: wav 太小"); return }
        val pcm = ShortArray((bytes.size - 44) / 2)
        java.nio.ByteBuffer.wrap(bytes, 44, bytes.size - 44)
            .order(java.nio.ByteOrder.LITTLE_ENDIAN)
            .asShortBuffer().get(pcm)
        AppLog.i(TAG, "replay: ${pcm.size / 16000.0}s peak=${peakOf(pcm)}")
        val vp = com.naoacrtoc.app.audio.VoicePlayer()
        vp.requestFocus(context)
        vp.play(pcm, SR)
        Thread.sleep(pcm.size * 1000L / SR + 300)
        vp.stop()
        vp.releaseFocus(context)
        AppLog.i(TAG, "replay: done")
    }
}
