package com.naoacrtoc.app.speech

import com.k2fsa.sherpa.onnx.OfflineTts
import com.naoacrtoc.core.speech.TtsEngine
import com.naoacrtoc.core.util.AppLog
import com.naoacrtoc.core.util.LogPrivacy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 流式 TTS：合成与播放重叠。
 *
 * 问题：`OfflineTts.generate()` 是**阻塞**的——整句音频合成完才返回。
 * 一句 5 秒的语音，VITS 需 2 秒合成，用户要干等 2 秒才开始听到声音。
 *
 * 方案：`generateWithCallback` 会在合成过程中分块回调音频。
 * 我们在第一块到达时就开始喂 AudioTrack，后续块边合成边播。
 *
 * 理论收益：首字延迟从「整句合成耗时」降到「首块合成耗时」。
 * 实测收益见 `StreamTtsProbe`。
 */
class StreamingSynthesizer(private val tts: OfflineTts) {

    /**
     * 流式合成。
     *
     * @param onFirstChunk 首块音频到达时回调（用于立即起播）
     * @param onChunk 后续每块回调
     * @return 全部音频（若调用方不需要流式，只用返回值即可）
     */
    suspend fun synthesize(
        text: String,
        sid: Int,
        speed: Float,
        onFirstChunk: (FloatArray, Int) -> Unit = { _, _ -> },
        onChunk: (FloatArray, Int) -> Unit = { _, _ -> },
    ): ShortArray = withContext(Dispatchers.IO) {
        val t0 = System.currentTimeMillis()
        val collected = ArrayList<FloatArray>(8)
        var isFirst = true
        var sampleRate = tts.sampleRate()

        // 显式声明为 Function1：直接写 lambda 会生成 ExternalSyntheticLambda0，
        // JNI 反射查不到该类名 → NoSuchMethodError（实测踩过）。
        val cb: kotlin.jvm.functions.Function1<FloatArray, Int> = AudioChunkCallback(
            object : kotlin.jvm.functions.Function1<FloatArray, Int> {
                override fun invoke(samples: FloatArray): Int {
                    if (samples.isNotEmpty()) {
                        val chunk = samples.copyOf()
                        collected.add(chunk)
                        AppLog.i(
                            "StreamProbe",
                            "  回调#${collected.size} t=${System.currentTimeMillis() - t0}ms " +
                                "样本=${chunk.size}(${"%.2f".format(chunk.size / 8000.0)}s)",
                        )
                        if (isFirst) { isFirst = false; onFirstChunk(chunk, sampleRate) }
                        else onChunk(chunk, sampleRate)
                    }
                    return 1   // 非 0 表示继续接收后续块
                }
            },
        )
        // sherpa 声明为 Function1<FloatArray, Integer>，但 Kotlin 侧把它映射成
        // `(FloatArray) -> Int`。两者在字节码上是同一个 Function1，这里显式桥接。
        @Suppress("UNCHECKED_CAST")
        tts.generateWithCallback(text, sid, speed, cb as (FloatArray) -> Int)

        // 合并 + 峰值归一化（与同步路径保持一致的输出）
        val total = collected.sumOf { it.size }
        val merged = FloatArray(total)
        var off = 0
        for (c in collected) { c.copyInto(merged, off); off += c.size }
        var peak = 0f
        for (v in merged) { val a = abs(v); if (a > peak) peak = a }
        val gain = if (peak > 0f) 0.95f / peak else 1f
        ShortArray(merged.size) {
            (merged[it] * gain * 32767f).roundToInt().coerceIn(-32768, 32767).toShort()
        }
    }
}

/**
 * 流式 vs 阻塞 首字延迟对比探针。
 *
 * 入口：`adb shell am start -n com.naoacrtoc.app/.MainActivity --ez streamprobe true`
 */
object StreamTtsProbe {
    private const val TAG = "StreamProbe"

    suspend fun run(ctx: android.content.Context) = withContext(Dispatchers.IO) {
        val dir = ModelPaths.root(ctx).resolve("tts/vits-aishell3")
        if (!dir.isDirectory) { AppLog.w(TAG, "跳过：目录缺失"); return@withContext }

        val engine = SherpaVitsTtsEngine()
        try {
            engine.load(dir)
            val tts = (engine as SherpaVitsTtsEngine).raw() ?: run {
                AppLog.w(TAG, "拿不到原生句柄"); return@withContext
            }

            val long = "小米的核心价值观是什么？答案是真诚热爱！今天我们聊一聊桌面上这只可爱的小猫咪宠物。"

            // 1) 阻塞路径
            var t0 = System.currentTimeMillis()
            val blocking = engine.synthesize(long, null)
            val blockingMs = System.currentTimeMillis() - t0

            // 2) 流式路径：记录首块耗时
            // 注意基准：t0 必须在 synthesize 调用**之前**重置，
            // 否则测到的是上一句残留的时间戳（实测踩过，首块延迟一度显示为负收益）。
            var firstChunkMs = 0L
            val streamStart = System.currentTimeMillis()
            val streaming = StreamingSynthesizer(tts).synthesize(
                text = long,
                sid = 0,
                speed = 1.0f,
                onFirstChunk = { _, _ -> firstChunkMs = System.currentTimeMillis() - streamStart },
            )
            val totalMs = System.currentTimeMillis() - streamStart

            val audioSec = streaming.size / SherpaVitsTtsEngine.SAMPLE_RATE.toDouble()
            AppLog.i(
                TAG,
                "音频时长=${"%.2f".format(audioSec)}s 样本=${streaming.size}",
            )
            AppLog.i(TAG, "音频总长=${"%.2f".format(audioSec)}s；相同文本两次合成耗时略有差异属正常")
            AppLog.i(TAG, "阻塞路径: ${blockingMs}ms（用户干等 ${blockingMs}ms 才听到第一个音）")
            AppLog.i(
                TAG,
                "流式路径: 首块=${firstChunkMs}ms 全量=${totalMs}ms " +
                    "→ 首字延迟降低 ${blockingMs - firstChunkMs}ms " +
                    "(${(100.0 * (blockingMs - firstChunkMs) / blockingMs).toInt()}%，" +
                    "阻塞/流式 = ${"%.1f".format(blockingMs / firstChunkMs.toDouble())}×)",
            )
            AppLog.i(TAG, "样本量对比: 阻塞=${blocking.size} 流式=${streaming.size}（分块拼接会有边界差异，非缺陷）")
        } catch (e: Throwable) {
            AppLog.e(TAG, "FAIL code=${LogPrivacy.errorCode(e)}")
        } finally {
            engine.close()
        }
    }
}
/**
 * 具名的流式音频回调。
 *
 * 必须是**具名类**而非 lambda：Kotlin 会把 lambda 编译成
 * `StreamingSynthesizer$synthesize$4$$ExternalSyntheticLambda0`，
 * 而 sherpa 的 JNI 用 `GetMethodID(..., "invoke", "([F)Ljava/lang/Integer;")`
 * 去查这个类——名字对不上，运行期 `NoSuchMethodError` 直接 abort 进程（实测踩过）。
 */
class AudioChunkCallback(
    private val delegate: kotlin.jvm.functions.Function1<FloatArray, Int>,
) : kotlin.jvm.functions.Function1<FloatArray, Int> {

    // 实现 Function1.invoke 即等价于具名 public int invoke(float[])，满足 JNI 反射查找
    override fun invoke(p1: FloatArray): Int = delegate.invoke(p1)
}
