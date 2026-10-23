package com.naoacrtoc.app.speech

import com.k2fsa.sherpa.onnx.OfflineTts
import com.naoacrtoc.core.speech.TtsEngine
import com.naoacrtoc.core.util.AppLog
import java.io.File

/**
 * 语音引擎**可解释路由表**（D-ROUTE-01，ADR-016）。
 *
 * 架构动机：「英语没有声音」缺陷链 = TTS 择档判据散落在 ConversationEngine 硬编码
 * （cmn_dict 缺失 → Kokoro **静默**回落 VITS(zh-only) → en 请求喂中文 lexicon → 无声）。
 * 本文件把「择档 = **判据 × 能力 × 音色** 的显式决策链」收敛成单点：
 *
 *  - **有序候选**（优先级由数组顺序承载，新增引擎 = 插入一条 Entry，零散改）；
 *  - **就绪判据** = 缺失文件/目录列表（[SpeechRouteEntry.readiness]）——判据失败
 *    必须带**文件名清单**写 log，杜绝静默回落；
 *  - **语言能力** = [com.naoacrtoc.core.speech.TtsEngine.supportedLanguages]，路由按
 *    needLangs 比对：全覆盖 > 部分覆盖（降拣+**无声警示**） > 无候选（显式失败）；
 *  - **per-lang 音色** = [SpeechRouteEntry.sidFor]（引擎音色语义内聚注册表，
 *    ConversationEngine 不再硬编码 sid 数字）。
 *
 * 可靠更换语义：新引擎 = ①实现 [TtsEngine] ②如实声明 supportedLanguages/
 * nativeSampleRate ③插一条 [SpeechRouteEntry]。路由决策每步都写 log（可回溯）。
 *
 * **禁止**回落到系统 TTS / ASR（ADR-006 / F-02）：无候选满足判据时显式失败或
 * 显式降拣（带警示），永不静默。
 */
object SpeechRouter {

    private const val TAG = "SpeechRouter"

    /**
     * 流式合成引擎能力通道。
     * VITS(/同构引擎) 暴露 sherpa 原生句柄给 [StreamingSynthesizer] 做句内流式；
     * Kokoro/Supertonic 等整句引擎返回 null。消费端 = ConversationEngine
     * （`engine as? StreamingCapableTts`，替代原 `engine is X` instanceof 特判）。
     */
    interface StreamingCapableTts {
        fun raw(): OfflineTts?
    }

    /** 有序 TTS 候选条目 */
    class TtsEntry(
        val engineId: String,
        /** 模型目录解析（ModelPaths 约定路径） */
        val modelDir: (root: File) -> File,
        /** 就绪判据：返回**缺失清单**（空 = 可加载）。判据必须与引擎 load 的 requireFiles 一致。 */
        val readiness: (dir: File) -> List<String>,
        /** per-lang 音色（sid）；未覆盖语种 → 引擎内建 resolveSid 语义 */
        val sidFor: Map<String, Int> = emptyMap(),
    ) {
        /** 惰性新建引擎实例（旧值不重用——每次装配独立） */
        fun newEngine(): TtsEngine = when (engineId) {
            SherpaKokoroTtsEngine.ENGINE_ID -> SherpaKokoroTtsEngine()
            SherpaVitsTtsEngine.ENGINE_ID -> SherpaVitsTtsEngine()
            SupertonicTtsEngine.ENGINE_ID -> SupertonicTtsEngine()
            else -> throw IllegalStateException("未注册的 TTS 引擎实现: $engineId")
        }
    }

    /** TTS 路由决策结果（选中条目 + 解释链） */
    class TtsRoute(
        val entry: TtsEntry,
        /** 逐候选解释链（logcat 之外可取的判读面——探针/文档用） */
        val reasons: List<String>,
    )

    /** ADR-008 模型根目录下的 TTS 有序候选（1=最优先）。 */
    private fun ttsCandidates(root: File): List<TtsEntry> = listOf(
        // #1 Kokoro zh-en 双语（24k）。判据必须与 SherpaKokoroTtsEngine.load 一致。
        TtsEntry(
            engineId = SherpaKokoroTtsEngine.ENGINE_ID,
            modelDir = { r -> File(r, "tts/kokoro-multi-lang-v1_1") },
            readiness = { d ->
                buildList {
                    val m = listOf("model.int8.onnx", "model.onnx")
                        .none { File(d, it).isFile && File(d, it).length() > 0L }
                    if (m) add("model(.int8).onnx")
                    if (!(File(d, "voices.bin").isFile)) add("voices.bin")
                    if (!(File(d, "tokens.txt").isFile)) add("tokens.txt")
                    if (!(File(d, "lexicon-zh.txt").isFile)) add("lexicon-zh.txt")
                    // 就绪判据核心（D-ASR-01→D-VER-01 钉根）：espeak 中文数据就绪，
                    // 防「flat 文件半装态」加载期崩溃（cmn_dict 为文档即判据）
                    if (!(File(d, "espeak-ng-data/cmn_dict").isFile)) add("espeak-ng-data/cmn_dict")
                    if (!(File(d, "dict").isDirectory)) add("dict/")
                }
            },
            sidFor = mapOf(
                "zh" to SherpaKokoroTtsEngine.DEFAULT_ZH_SID,  // zf_083
                "en" to SherpaKokoroTtsEngine.DEFAULT_EN_SID,  // af_maple
            ),
        ),
        // #2 VITS aishell3 纯中文保底（8k；能力面 zh——en 请求会被无声警示）
        TtsEntry(
            engineId = SherpaVitsTtsEngine.ENGINE_ID,
            modelDir = { r -> File(r, "tts/vits-aishell3") },
            readiness = { d ->
                buildList {
                    if (!(File(d, "model.onnx").isFile)) add("model.onnx")
                    if (!(File(d, "lexicon.txt").isFile)) add("lexicon.txt")
                    if (!(File(d, "tokens.txt").isFile)) add("tokens.txt")
                    if (!(File(d, "rule.far").isFile)) add("rule.far")
                    if (!(File(d, "dict").isDirectory)) add("dict/")
                }
            },
            sidFor = mapOf("zh" to 0),
        ),
        // #3 Supertonic（en 实时 44.1k int8）。assets 无资产源——判据 fail 自然不可选，
        //    **展示注册表可更换语义**（补资产+此条已就位=零代码变更启用）。
        TtsEntry(
            engineId = SupertonicTtsEngine.ENGINE_ID,
            modelDir = { r -> File(r, "tts/supertonic-int8") },
            readiness = { d ->
                buildList {
                    listOf(
                        "duration_predictor.int8.onnx", "text_encoder.int8.onnx",
                        "vector_estimator.int8.onnx", "vocoder.int8.onnx",
                        "tts.json", "unicode_indexer.bin", "voice.bin",
                    ).forEach { if (!(File(d, it).isFile)) add(it) }
                }
            },
            sidFor = mapOf("en" to 0),
        ),
    )

    /**
     * TTS 择档。决策链每步写 log（可解释面）：
     *
     * ```
     * [SpeechRouter] ── TTS 路由需要 [zh, en] ──
     * [SpeechRouter]   #1 sherpa-kokoro… 判据未就绪: [espeak-ng-data/cmn_dict, dict/]
     * [SpeechRouter]   #2 sherpa-vits…    判据就绪；能力缺 [en]（en 输出将无声）
     * [SpeechRouter]   → 选中 #2（部分能力降拣+无声警示）
     * ```
     *
     * 返回 null 口径：**所有候选判据未就绪**（无引擎可 load）——调用方应显式失败（F-02）。
     * 存在部分能力候选时返回该候选（生产可用性优先：zh 主对话仍有声），无声警示在链内。
     */
    fun selectTts(root: File, needLangs: Set<String>): TtsRoute? {
        AppLog.i(TAG, "── TTS 路由需要 $needLangs ──")
        val reasons = ArrayList<String>()
        val readyOnes = ArrayList<TtsEntry>()
        for ((i, e) in ttsCandidates(root).withIndex()) {
            val dir = e.modelDir(root)
            val missing = e.readiness(dir)
            if (missing.isNotEmpty()) {
                val line = "#${i + 1} ${e.engineId} 判据未就绪($dir): $missing"
                AppLog.i(TAG, line); reasons += line
                continue
            }
            val langs = e.newEngine().supportedLanguages
            val missingLangs = needLangs - langs
            if (missingLangs.isEmpty()) {
                val line = "#${i + 1} ${e.engineId} 判据就绪 + 语言全覆盖 → 命中"
                AppLog.i(TAG, line); reasons += line
                return TtsRoute(e, reasons).also { AppLog.i(TAG, "→ 选中 ${e.engineId}（全覆盖）") }
            }
            val line = "#${i + 1} ${e.engineId} 判据就绪；能力缺 $missingLangs" +
                "（支持 $langs）——缺语输出将无声"
            AppLog.i(TAG, line); reasons += line
            readyOnes += e
        }
        val first = readyOnes.firstOrNull() ?: run {
            AppLog.i(TAG, "→ 无候选判据就绪（显式失败口径，F-02）")
            return null
        }
        val line = "→ 降拣 ${first.engineId}（部分能力；无声警示已出）"
        AppLog.i(TAG, line); reasons += line
        return TtsRoute(first, reasons)
    }
}
