package com.naoacrtoc.app.speech

import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import com.naoacrtoc.core.speech.ModelMissingException
import com.naoacrtoc.core.speech.TtsEngine
import com.naoacrtoc.core.util.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * sherpa-onnx VITS（aishell3）中文 TTS 实现（ADR-004 / F-06）。
 *
 * 定位：**Kokoro 的保底方案**。
 * Kokoro 走 GitHub Releases，在本机会限速/断流；本实现走 ModelScope（14MB/s），
 * 纯中文、模型仅 29MB，可靠性高但音色自然度不及 Kokoro。
 *
 * 模型目录（`vits-aishell3`）必需文件：
 *   model.onnx / lexicon.txt / tokens.txt / rule.far / dict/jieba.dict.txt
 *
 * **禁止**回落到系统 [android.speech.tts.TextToSpeech]（ADR-006 / F-02）。
 */
class SherpaVitsTtsEngine(
    override val engineId: String = ENGINE_ID,
) : TtsEngine, SpeechRouter.StreamingCapableTts {

    private var tts: OfflineTts? = null

    // D-ROUTE-01 能力声明：aishell3 为纯中文模型（内置英文/多音素词表），
    // 对拉丁文本产出的波形不可懂——**如实声明 zh**，en 请求由路由层拒绝/择他。
    override val supportedLanguages: Set<String> = setOf("zh")
    override val nativeSampleRate: Int = SAMPLE_RATE

    /** aishell3 共 174 个说话人；这里只暴露常用中文音色名，实际 id 见启动日志 */
    override val voices: Map<String, String> = mapOf(
        "0" to "中文女声-默认",
        "10" to "中文女声-明亮",
        "30" to "中文男声-默认",
        "60" to "中文男声-浑厚",
    )

    override suspend fun load(modelDir: File) {
        withContext(Dispatchers.IO) {
            requireFiles(modelDir, "model.onnx", "lexicon.txt", "tokens.txt", "rule.far")
            requireDir(modelDir, "dict")

            val vits = OfflineTtsVitsModelConfig(
                model = File(modelDir, "model.onnx").absolutePath,
                lexicon = File(modelDir, "lexicon.txt").absolutePath,
                tokens = File(modelDir, "tokens.txt").absolutePath,
                dictDir = File(modelDir, "dict").absolutePath,
            )
            val cfg = OfflineTtsConfig(
                model = OfflineTtsModelConfig(vits = vits),
                // 数字/日期/电话规则化；rule.far 是 icefall 编译后的规则档案
                ruleFars = File(modelDir, "rule.far").absolutePath,
                maxNumSentences = 1,
            )
            // 降低采样噪声：sherpa 默认 noiseScale=0.667，同一句每次合成波形不同，
            // 会让基于合成音频的识别测试在 CER 上大幅抖动（实测 0.00↔0.50）。
            // 设置页（PetTextWindow）：参数走 Prefs（构造点 attach 上下文、
            // load 时读取，运行中不变——引擎参数中途改写会引发竞态）。
            val c = ctx
            if (c != null) {
                val p = com.naoacrtoc.app.settings.Prefs
                vits.noiseScale = p.noiseScale(c)
                vits.noiseScaleW = p.noiseScaleW(c)
                defaultSid = p.speakerId(c)
                speed = p.speed(c)
            }
            tts = OfflineTts(null, cfg)
            AppLog.i(
                TAG,
                "VITS TTS 就绪: ${modelDir.name} sr=${tts?.sampleRate()} " +
                    "speakers=${tts?.numSpeakers()}",
            )
        }
    }

    /** 暴露原生句柄给流式合成器（StreamingSynthesizer）使用 */
    override fun raw(): OfflineTts? = tts

    /** 设置页派生（Prefs）：默认说话人与语速；load() 时刷新 */
    var defaultSid: Int = DEFAULT_SID
    var speed: Float = SPEED

    /**
     * 构造点注入 Context（接口 load(modelDir) 形态不动，Context 走旁路）。
     * 必须在 load() 之前调用；缺省（探针环境）则用常量回退，行为同旧版。
     */
    fun attach(context: android.content.Context) {
        ctx = context.applicationContext
    }

    private var ctx: android.content.Context? = null

    override fun close() {
        tts = null
    }

    override suspend fun synthesize(text: String, voiceId: String?): ShortArray =
        withContext(Dispatchers.IO) {
            val engine = tts ?: throw ModelMissingException(engineId, "未加载")
            val sid = voiceId?.toIntOrNull() ?: defaultSid
            val audio = engine.generate(text, sid, speed)
            val f = audio.samples
            var peak = 0f
            for (v in f) { val a = abs(v); if (a > peak) peak = a }
            val gain = if (peak > 0f) 0.95f / peak else 1f
            ShortArray(f.size) {
                (f[it] * gain * 32767f).roundToInt().coerceIn(-32768, 32767).toShort()
            }.also {
                AppLog.i(TAG, "合成 ${text.length} 字 → ${it.size} 采样 @${audio.sampleRate}Hz sid=$sid")
            }
        }

    private fun requireFiles(dir: File, vararg names: String) {
        names.forEach { n ->
            val f = File(dir, n)
            if (!f.exists() || f.length() == 0L) {
                throw ModelMissingException(engineId, "${dir.absolutePath}/$n 缺失")
            }
        }
    }

    private fun requireDir(dir: File, name: String) {
        if (!File(dir, name).isDirectory) {
            throw ModelMissingException(engineId, "${dir.absolutePath}/$name 目录缺失")
        }
    }

    companion object {
        const val ENGINE_ID = "sherpa-vits-zh-aishell3"
        const val SAMPLE_RATE = 8_000   // 实测 sherpa 加载该模型后返回 8000，勿改
        const val DEFAULT_SID = 0
        const val SPEED = 1.0f        // Prefs 缺省时回退该值
        private const val TAG = "SherpaVitsTts"
    }
}