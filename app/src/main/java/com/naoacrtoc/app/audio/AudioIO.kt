package com.naoacrtoc.app.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import com.naoacrtoc.core.util.AppLog
import com.naoacrtoc.core.util.LogPrivacy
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
        var rec = try {
            // DEF-5（2026-10-26 一加5T d5b395cf 实测）：该 ROM 上 VOICE_RECOGNITION 源
            // 深度衰减（同句同环境 SrcTest 对照：peak=88 vs MIC peak=3818）；生产监听
            // 0/395 语音帧 →「在听→没有回答→待机中」根因（桌宠与聊天页同源同症）。
            // 改用 MIC 源——与 VadCal/MicProbe/SrcTest 校准基准同源，阈值 300 校准面成立。
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE, CHANNEL_IN, ENCODING, minBuf * 2,
            )
        } catch (e: SecurityException) {
            AppLog.e(TAG, "无 RECORD_AUDIO 权限")
            return false
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            AppLog.e(TAG, "AudioRecord 初始化失败")
            rec.release()
            return false
        }

        // ── DEF-13c 拾音效果链（2026-10-27 用户实报「我就跟他说一句,聊天记录
        // 没有;七/刀/哦/咱们都不是我说的」）──
        //
        // 病实况（VadGainProbe 扫描 + 时间窗交叉定案）：
        //  - 用户真声录入 OK（4 个 -user- WAV peak 956-12603、VAD 触帧 34-48）
        //    ——但远场/无降噪下 SNR 崩（voice 分量 232-463 vs 底噪 130-220）。
        //  - ASR ×29 增益只能救电平、救不了分离度 → 解码成错误单字
        //   （「咱们/哦/七/刀」其实是他话语的畸形解码，不是环境词）；
        //  - 部分话语窗 VAD 概率落灰区 → 0 帧 → 被 DEF-13 静默拦截刀连坐。
        //  - VadGainProbe 扫描否决固定增益刀：Silero 触判率对增益**非单调**
        //    （×20 全灭/×60 clip 反虚高 76%）——不可用。
        //
        // 对策：Android audiofx 系统效果链挂 AudioRecord session——
        //  NoiseSuppressor（降底噪=提 SNR）+ AutomaticGainControl（近说话
        // 自动增益）+ AcousticEchoCanceler（顺带协助「机自声回环」面）。
        // 设备不支持则 create 返回 null（零风险跳过，打日志留证）。
        runCatching {
            val sid = rec.audioSessionId
            val ns = android.media.audiofx.NoiseSuppressor.create(sid)
            val agc = android.media.audiofx.AutomaticGainControl.create(sid)
            val aec = android.media.audiofx.AcousticEchoCanceler.create(sid)
            ns?.enabled = true
            agc?.enabled = true
            aec?.enabled = true
            AppLog.i(
                TAG,
                "拾音效果链(session=$sid): NS=${ns?.let { it.enabled }} " +
                    "AGC=${agc?.let { it.enabled }} AEC=${aec?.let { it.enabled }}",
            )
        }.onFailure {
            AppLog.w(TAG, "拾音效果链挂接失败（跳过，原始链照跑）: code=${LogPrivacy.errorCode(it)}")
        }

        // ── DEF-6 开场零帧自愈（2026-10-26 连续对话回听链实测）──
        //
        // OnePlus d5b395cf：上一轮 TTS AudioTrack release 后立刻重开 AudioRecord
        // （SessionEnded→自动回听延迟仅 400ms），该 ROM 的 AudioFlinger 会把
        // input patch 接到退役输出轨 → 读帧计数正常、**内容为数字零帧**
        // （EnergyVad 数学定罪：底噪 rms≈214 必判语音，0/398 帧 ⟹ 帧幅≈0）。
        // 手动轮（冷启动无播放史）同源同参数正常——差异只在「紧邻播放后重开」。
        //
        // 自愈：开场同步读 1 帧（20ms），rms 峰值 < 10（环境底噪≈214 不会误命中，
        // 用户开口更不会）→ 判定数字静音 → 停止/释放/重建/再启一次（擦补丁残留）。
        // 重建后仍零帧 → 照常继续（VAD/8s 空窗兜底原行为不变，不二次重试）。
        rec.startRecording()
        val probe = ShortArray(frameSize)
        val nProbe = rec.read(probe, 0, frameSize)
        var peak = if (nProbe > 0) probe.maxAbs() else -1
        if (nProbe > 0 && peak in 0..9) {
            AppLog.w(TAG, "开场零帧（peak=$peak）→ 重建 AudioRecord（DEF-6 ROM input patch 自愈）")
            runCatching { rec.stop(); rec.release() }
            rec = try {
                AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    SAMPLE_RATE, CHANNEL_IN, ENCODING, minBuf * 2,
                )
            } catch (e: Throwable) {
                AppLog.e(TAG, "重建 AudioRecord 失败: code=${LogPrivacy.errorCode(e)}")
                return false
            }
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                AppLog.e(TAG, "重建 AudioRecord 初始化失败")
                rec.release()
                return false
            }
            rec.startRecording()
            runCatching {
                // DEF-13c：重建换了 session，效果链需重挂
                val sid = rec.audioSessionId
                val ns = android.media.audiofx.NoiseSuppressor.create(sid)
                val agc = android.media.audiofx.AutomaticGainControl.create(sid)
                val aec = android.media.audiofx.AcousticEchoCanceler.create(sid)
                ns?.enabled = true
                agc?.enabled = true
                aec?.enabled = true
                AppLog.i(TAG, "拾音效果链重挂(重建后): NS=${ns?.let { it.enabled }} AGC=${agc?.let { it.enabled }} AEC=${aec?.let { it.enabled }}")
            }
            val n2 = rec.read(probe, 0, frameSize)
            peak = if (n2 > 0) probe.maxAbs() else -1
            AppLog.i(TAG, "重建后探测: n=$n2 peak=$peak")
        }
        record = rec
        running.set(true)
        // 探测帧不丢音：正常路径下（含重建后）首帧照常进链——零行为差
        if (nProbe > 0 || peak > 0) onFrame(probe.copyOf())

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

        /** 帧峰值观测（DEF-6 自愈判据共用；绝对值 max） */
        private fun ShortArray.maxAbs(): Int {
            var m = 0
            for (v in this) {
                val a = kotlin.math.abs(v.toInt())
                if (a > m) m = a
            }
            return m
        }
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
    /** 是否已 kick 过（AudioTrack.start 只应在首块数据入缓冲后调用一次） */
    private val started = AtomicBoolean(false)

    /** 音频焦点请求句柄（API 26+） */
    private var focusRequest: android.media.AudioFocusRequest? = null

    /**
     * 请求音频焦点。
     *
     * 必须显式申请：若其他应用（音乐/视频/通话）持有焦点，
     * AudioTrack 仍会「成功接收帧」（日志可见 frames delivered）
     * 但**实际不发声** —— 实测「说话中但没有声音」的一种成因。
     *
     * @param context 任意 Context（用 applicationContext 避免泄漏）
     */
    /**
     * DEF-9（2026-10-26 判定）长期 no-op：本机焦点请求触发 ROM 焦点鸭化反应。
     *
     * 实验链（带焦点版每个证据）：
     *  1. 每次「请求焦点 → 起播」后 ~0.9-1.4s，系统派发 LOSS_TRANSIENT(-3)
     *     （仅我们自己在 req/abandon，无其他竞争者——查 MediaFocusControl 全账）；
     *  2. 主混音器音量层被灌 ~-35dB 鸭化（13.6s 20s 用户音实测 HAL 功率：
     *     首 0.9s -12dB → 忽变 -47dB 恒位；满幅 440Hz 纯音同时间窗量变）；
     *  3. 部分 fresh DIRECT（16k/24k）输出 patch 落 DEVICE_NONE = 数据写入空气
     *     （afX.txt 多线程 device 列对照：设备 NONE 全部为焦点版轨，可听轨全
     *      SPEAKER 0x2）；playbackHead=帧全量消费但耳机听 giao 无声。
     *  同一版禁焦点后：A 哔 1.7s/16k ✓、B 哔 2s/24k ✓、petsay 会话回复 ✓、
     *  用户真声追问 ✓（21:54-21:58 五关耳测，零鸭化零盲管）。
     *
     * 成本对照：其他媒体焦点优先让位 vs 每句被鸭成静音——桌宠生命周期内
     * 「零丢音」为第一约束（冻结面 F-02 精神）。将来若多源语音冲突可见，
     * 换行恢复路径：USAGE_ASSISTANT 属性（助手类位面免鸭管辖）优先试。
     */
    fun requestFocus(context: Context) {
        // 长期 no-op（判据留证如上；releaseFocus 同态无效化，调用面不翻）
    }



    fun releaseFocus(context: Context) {
        runCatching {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                focusRequest?.let { am.abandonAudioFocusRequest(it) }
                focusRequest = null
            } else {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(null)
            }
        }
    }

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
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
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
        // DEF-9 播放头探针（判据面留证基线）：总帧数在此，stop 面 head 与之对照
        com.naoacrtoc.core.util.AppLog.i(TAG, "play: frames=${pcm.size} sr=$sampleRate")
    }

    /**
     * 流式播放：创建轨道后可以多次 [append]，配合合成回调实现边合成边播。
     *
     * **必须先写数据、后 [kick] 启动**（见 kick 注释）——不能在这里 play()。
     */
    @SuppressLint("MissingPermission")
    fun beginStream(sampleRate: Int): AudioTrack {
        stop()
        val t = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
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
        // 注意：不在此处 play()。空轨道上 start() 会让 AudioFlinger 把轨道
        // 以 BUFFER TIMEOUT 踢出活跃列表（实测日志：
        //   AudioFlinger: BUFFER TIMEOUT: remove(159) from active list
        // 且该轨道在 flinger 侧从未获得音量（G dB -inf）→ 播放头永远为 0）。
        track = t
        started.set(false)
        return t
    }

    /**
     * 在第一块数据写入 AudioTrack 缓冲后调用，真正 start 播放。
     * 「先填缓冲、再 start」是所有主流播放器的做法，
     * 能避开 OEM AudioFlinger 的 BUFFER TIMEOUT 淘汰机制。
     */
    fun kick() {
        val t = track ?: return
        if (started.compareAndSet(false, true)) {
            runCatching { t.play() }
                .onFailure { com.naoacrtoc.core.util.AppLog.w(TAG, "kick 失败: code=${LogPrivacy.errorCode(it)}") }
        }
        playing.set(true)
    }

    fun stop() {
        playing.set(false)
        started.set(false)
        runCatching {
            track?.let { t ->
                // DEF-9 播放头探针（判据面，release 前必须读——release 后失效）：
                //   head≈0      → 帧从未被混音器消费（轨道未进活跃列表，静默死亡；
                //                  同族=beginStream 注释里的 BUFFER TIMEOUT 现象）
                //   head≈总帧数 → 帧已全部吃进 AudioFlinger（数据到过 sink，
                //                  无声音因在输出路由/音量面之后，另查方向）
                val head = runCatching { t.playbackHeadPosition }.getOrDefault(-1)
                com.naoacrtoc.core.util.AppLog.i(TAG, "stop: playbackHead=$head state=${t.state}")
                t.stop()
                t.release()
            }
        }
        track = null
    }

    companion object {
        private const val TAG = "VoicePlayer"
    }
}