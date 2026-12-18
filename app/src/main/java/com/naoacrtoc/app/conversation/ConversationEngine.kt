package com.naoacrtoc.app.conversation

import com.naoacrtoc.app.settings.Prefs
import com.naoacrtoc.app.speech.ModelInstaller
import com.naoacrtoc.app.speech.AppRouteRegistry
import android.content.Context
import com.naoacrtoc.app.audio.MicCapture
import com.naoacrtoc.app.audio.VoicePlayer
import com.naoacrtoc.app.engine.AppEngines
import com.naoacrtoc.app.llm.LlamaLlmPort
import com.naoacrtoc.app.speech.SherpaAsrEngine
import com.naoacrtoc.app.speech.SherpaKokoroTtsEngine
import com.naoacrtoc.app.speech.SherpaVitsTtsEngine
import com.naoacrtoc.app.speech.StreamingSynthesizer
import com.naoacrtoc.app.speech.ModelPaths
import com.naoacrtoc.app.speech.SpeechRouter
import com.naoacrtoc.core.pipeline.CannedTemplateGate
import com.naoacrtoc.core.pipeline.InjectedSource
import com.naoacrtoc.core.pipeline.PetPromptBuilder
import com.naoacrtoc.core.pipeline.detectInputLanguage
import com.naoacrtoc.core.pipeline.PetState
import com.naoacrtoc.core.pipeline.Turn
import com.naoacrtoc.core.router.AppRouter
import com.naoacrtoc.core.router.RouteTable
import com.naoacrtoc.core.router.RouterEvent
import com.naoacrtoc.core.router.VoiceCache
import com.naoacrtoc.core.speech.EnergyVad
import com.naoacrtoc.core.speech.ModelMissingException
import com.naoacrtoc.core.speech.TtsEngine
import com.naoacrtoc.core.util.AppLog
import com.naoacrtoc.core.util.LogPrivacy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** 聊天页条目（微信式气泡；audio 非空时显示 ▶ 语音条可回放） */
data class ChatEntry(
    val role: Turn.Role,
    val text: String,
    /** 用户录音原声 / 宠物整句合成 PCM；null = 纯文字（无语音条） */
    val audio: ShortArray?,
    val sr: Int,
    val ts: Long,
    /**
     * DEF-8④：持久化 WAV 文件名（`files/chat-audio/` 内）。
     * 重启恢复条目 audio=null 但此键非空 → 聊天页照显 ▶，
     * 点击时 [ChatAudioStore.load] lazy 解码**回放缓存字节**（不重跑 TTS——
     * 用户要求「点播放时就播放对应的，不重复转换」）。
     */
    val audioFile: String? = null,
)

/**
 * 会话级观察者/记数出口（D-QTTS-r2 步 1）。
 *
 * - **null（生产路径）**：会话事件走构造器回调 `onState/onHeard/onAnswer` + VoicePlayer，
 *   语义零改变；
 * - **非 null（探针路径：convinject / convtest / 后续 petloop）**：会话事件只路由到 sink，
 *   生产回调被抑制 —— AppEngines 的 persist（onHeard/onAnswer 触发）与
 *   `_pipeline` 状态桥（onState 触发）随之天然断链，探针不污染聊天记录 / 不落盘 / 不惊动桌宠 UI。
 */
interface SessionSink {
    fun onState(s: PetState) {}
    fun onHeard(text: String) {}
    fun onSentence(text: String) {}
    fun onAnswer(text: String) {}
    /** 每句合成结果（STATIC 路径=整句合并块；供门禁记字节/首音频时间戳） */
    fun onTtsChunk(pcm: ShortArray, sampleRate: Int) {}
    /** 会话终态：true=正常完成（答案入答）；false=异常/提前返回 */
    fun onDone(success: Boolean) {}
}

/**
 * 实时语音对话循环。
 *
 * 完整链路（全部离线）：
 *   麦克风 → VAD → ASR → LLM(流式) → 句级切分 → TTS(流式) → 扬声器
 *
 * 关键设计（ADR-011 / F-11）：
 *  - **句级流水线**：第 1 句一到就送 TTS，此时 LLM 仍在生成后续 token
 *  - **流式合成**：TTS 用 generateWithCallback，边合成边喂 AudioTrack
 *  - LLM 的 token 回调只入队（Channel），由独立的合成协程消费
 *
 * 线程（ADR-002 / F-04）：
 *  - 本类运行在传入的 scope（IO）
 *  - LLM 由 LlamaLlmPort 内部串行化
 *  - TTS 合成与播放在同一协程内串行，但与 LLM 生成**并发**
 */
class ConversationEngine(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onState: (PetState) -> Unit,
    private val onHeard: (String) -> Unit,
    private val onAnswer: (String) -> Unit,
) {
    private val _state = MutableStateFlow(PetState.IDLE)

    /** DEF-8④ 轮音频持久化（用户「点播放放对应的、不重复转换」；AppEngines 清扫面同根同实例逻辑） */
    private val audioStore = ChatAudioStore(context)
    val state: StateFlow<PetState> = _state.asStateFlow()

    private val mic = MicCapture()
    private val player = VoicePlayer()

    /**
     * VAD：生产用 Silero（神经判别），加载失败退化 EnergyVad（能量法）。
     * lazy：首次取用（录音线程）时加载 onnx 模型，避免主线程构造开销。
     * R-16 依据见 SileroVad 类注释（VadProbe 三轮实测）。
     */
    private val vad: com.naoacrtoc.core.speech.VadDetector by lazy {
        // D-ROUTE-02：VAD 装配走注册表（主档 Silero 判据=assets 内 silero_vad.onnx 可读；
        // 保底 EnergyVad 退化语义保持——R-16 实测择档结构零变化）
        val entry = AppRouteRegistry.selectVad(context.assets)
        if (entry != null) {
            entry.newEngine()
        } else {
            AppLog.w(TAG, "Silero VAD 判据失格，退化 EnergyVad: assets 内 silero_vad.onnx 不可读")
            EnergyVad()
        }
    }

    private var asr: SherpaAsrEngine? = null
    private var tts: TtsEngine? = null
    /** D-ROUTE-01：TTS 路由命中条目（per-lang sid 语义内聚处，synthJob 侧查询） */
    private var ttsEntry: SpeechRouter.TtsEntry? = null
    private var rawTts: com.k2fsa.sherpa.onnx.OfflineTts? = null
    private var llm: LlamaLlmPort? = null

    /** 当前是否走“无 LLM”规则回复；内部下载或 SAF 自选任一存在即走 LLM 分支。 */
    val isLite: Boolean =
        !ModelInstaller.hasLlm(context) && Prefs.selectedModelPath(context) == null
    /**
     * prompt 构造器：风格/noThink 按**当前生效模型**在 init 时重建（见 refreshPrompt）——
     * 这是因为用户可在设置页把主模型换成 gemma/Qwen3 任意一族（任意自选 GGUF）。
     */
    private var prompt: PetPromptBuilder = PetPromptBuilder(style = ModelInstaller.PROMPT_STYLE, noThink = ModelInstaller.NO_THINK)

    /** init() 里调用：按优选模型重建 prompt 风格（换模型必带换模板） */
    private fun refreshPrompt() {
        val effName = Prefs.modelSourceName(context) ?: ModelInstaller.LLM_GGUF
        val style = ModelInstaller.promptStyleFor(effName)
        prompt = PetPromptBuilder(style = style, noThink = style == "qwen")
        AppLog.i("ConvEngine", "prompt style=$style (model=$effName)")
    }

    /**
     * D-ROUTE-03：单例缓存视图引用（TextCache = 全流程唯一文本缓存——
     * history/chatLog 两视图同实例；类型/API 与 D-ROUTE-02 分立实例完全同构，
     * 行为零变化，实例面从「2 分立」合流为「1 单例」）。
     */
    /** D-ROUTE-02：LLM 上下文历史（上限=8 轮——淘汰语义内置 BoundedHistory） */
    private val history = TextCache.history
    private var sessionJob: Job? = null

    /**
     * 聊天页数据源（ADR-015 同期新增）：
     * 比 [history] 多带**每轮音频**（用户录音 / 宠物整句合成 PCM），
     * 供微信式对话页气泡回放。上限 50 条（与 LLM context 的 8 轮解耦）。
     */
    private val chatLog = TextCache.chatLog

    /** 会话互斥锁：保证同一时刻只有一轮对话在跑（见 startListening 的崩溃说明） */
    private val sessionMutex = Mutex()

    /**
     * 会话级 sink（探针会话非空）。仅会话内（sessionMutex 临界区内）被置/清，
     * 由 [setState] 读取做事件路由；finally 清空，泄漏面=单会话窗口。
     */
    private var sessionSink: SessionSink? = null

    /**
     * 录音缓冲。
     *
     * 用并发容器而非 ArrayList：采集线程持续写入，而主协程与监视协程
     * 并发读取 `.isNotEmpty()` / `.size`，ArrayList 在这种用法下是数据竞争
     * （实测会导致状态判断错乱）。
     */
    // D-ROUTE-02：三大高性能缓存（core/router）——语音/文本缓存从「会话主控」剥离
    // （原 ConcurrentLinkedQueue<ShortArray> 无上限；ArrayDeque 手工 while-size 淘汰）。
    // D-ROUTE-03：recordBuf → VoiceCache.input（全流程唯一语音缓存单例的输入子区
    // 引用——同实例视图；「一个语音缓存」落地面）。
    private val recordBuf = VoiceCache.input

    private fun setState(s: PetState) {
        _state.value = s
        val sk = sessionSink
        if (sk != null) sk.onState(s) else onState(s)
    }

    /** 初始化引擎。模型缺失会显式失败（F-02）。 */
    suspend fun init(): Boolean = withContext(Dispatchers.IO) {
        // D-ROUTE-03：单例缓存复位（N-2 单实例约束下安全——探针/生产复用同引擎前
        // 清除旧轮残留；「不得有其他通道或流程」=缓存数据面同样单链复位）
        VoiceCache.clearAll()
        TextCache.clearAll()
        val root = ModelPaths.root(context)
        return@withContext try {
            val asrDir = ModelPaths.asrDir(context)
            // D-ASR-01：ASR 固定中英双语（zipformer transducer）——zh-CTC 中文主档已退役；
            // 模型缺失由 load() 显式抛 ModelMissingException（F-02 语义，无回落）。
            val llmDir = File(root, "llm")

            // D-ROUTE-01：TTS 择档走**可解释路由表**（判据×能力×音色单点收敛）。
            // 对照旧版：判据复制在 init + **静默**回落 VITS（cmn_dict 缺失→en 无声无解释）。
            // 新语义：逐候选判据/能力判写 log；无全覆盖时降拣+无声警示；
            // 全部候选判据未就绪 → 显式 ModelMissingException（F-02）。
            val ttsRoute = SpeechRouter.selectTts(root, needLangs = setOf("zh", "en"))
                ?: throw ModelMissingException(
                    "tts",
                    "${root.absolutePath}/tts（无候选判据就绪，逐候选解释见 SpeechRouter 日志）",
                )
            val entry = ttsRoute.entry
            val ttsDir = entry.modelDir(root)

            // D-ROUTE-02：ASR 装配走全通道注册表（DEF-20：判据=asr/sensevoice 2 件；
            // null=无候选就绪 → 显式 ModelMissingException，F-02 语义保持）
            // 语言档来自设置（用户裁决默认 auto；实测 en 在退化音质上更准）。
            val asrEntry = AppRouteRegistry.selectAsr(root, Prefs.asrLanguage(context))
                ?: throw ModelMissingException(
                    "asr",
                    "${root.absolutePath}/asr/sensevoice（无候选判据就绪，逐候选解释见 AppRouteRegistry 日志）",
                )
            asr = asrEntry.newEngine().also { it.load(asrDir) }
            AppLog.i(TAG, "ASR 档位: ${asrEntry.engineId}")
            tts = entry.newEngine().also {
                (it as? SherpaVitsTtsEngine)?.attach(context)  // VITS 特有：Prefs 派生参数旁路（接口形态不动）
                it.load(ttsDir)
            }
            ttsEntry = entry
            rawTts = (tts as? SpeechRouter.StreamingCapableTts)?.raw()  // null=整句合成路径（Kokoro/Supertonic）
            AppLog.i(TAG, "TTS 档位: ${entry.engineId}（路由链 ${ttsRoute.reasons.size} 步，逐条见 SpeechRouter）")
            // D-ROUTE-02：路由决策事件广播（观测面——桌宠/聊天页/探针可订阅）
            AppRouter.publish(
                RouterEvent.TtsEngineSelected(
                    engineId = entry.engineId,
                    nativeSampleRate = tts!!.nativeSampleRate,
                    reasons = ttsRoute.reasons.size,
                ),
            )
            // 注意：这里**不**调 warmUp —— 由调用方在 init 返回后串行调一次。
            // 若 init 内部已预热、外部又并发预热，两个 prefill 争用同一
            // llama context，实测报 llama_decode failed (ret=-1) 且损坏 KV cache。
            if (isLite) {
                AppLog.i(TAG, "无 LLM：跳过 LLM 装配（ASR + TTS 就绪）")
            } else {
                if (ModelInstaller.MODEL_SET == "lite") {
                    AppLog.i(TAG, "Lite：检测到已下载 LLM，按 Full 分支装配")
                }
                if (ModelInstaller.MODEL_SET == "full" && !ModelInstaller.hasLlm(context)) {
                    AppLog.i(TAG, "Full：检测到自选 LLM，按自选分支装配")
                }
                refreshPrompt()
                // SAF 自选（uri: 形式，ADR-015 零授权）走 /proc/self/fd 直通：
                // pfd 必须活到 ensureLoaded 完成（fd 关早 /proc/self/fd/N 即失效）。
                val sel = Prefs.openSelectedModel(context)
                llm = LlamaLlmPort(
                    llmDir,
                    nCtx = Prefs.nCtx(context),
                    nThreads = Prefs.nThreads(context),
                    ggufName = ModelInstaller.existingLlmName(context)
                        ?: ModelInstaller.LLM_GGUF,
                    ggufOverride = sel.first,
                    nameHint = Prefs.modelSourceName(context),
                ).also { it.ensureLoaded() }
                sel.second?.invoke()
            }

            // F-16 设置态分发（RouteTable=唯一拓扑事实源）：装配期恢复持久开关
            // ——任何 SessionEnded 只会在引擎就绪后发布，恢复必先于消费读（时序闭环）
            RouteTable.continuousDialog = Prefs.continuousDialog(context)

            AppLog.i(TAG, "全部引擎就绪")
            true
        } catch (e: Throwable) {
            AppLog.e(TAG, "引擎初始化失败: code=${LogPrivacy.errorCode(e)}")
            setState(PetState.ERROR)
            false
        }
    }

    /** 预热 LLM 的 KV 前缀缓存（ADR-012 / F-13-3），供 Service 后台调用 */
    suspend fun warmUp() = withContext(Dispatchers.IO) {
        if (isLite) {
            AppLog.i(TAG, "无 LLM，跳过预热")
            return@withContext
        }
        // 必须持有同一把锁：llama.cpp 绑定单一 context，
        // 预热与对话并发调用 prefill 会让 llama_batch_allocr::init 拿到
        // 半初始化状态 → SIGSEGV（fault addr 0x0）。
        // 崩溃栈：nativePrefill → llama_decode → llama_batch_allocr::init
        sessionMutex.withLock { llm?.warmUp(prompt) }
    }

    /** 当前是否正在对话（供点击做推一下说话/打断切换） */
    fun isBusy(): Boolean = _state.value != PetState.IDLE

    /**
     * 忙态判据（BEGIN-D-ROUTE-03b 裁决一收严）：state 非 IDLE **或 sessionJob 仍在途**。
     * 单看 state 存在竞速窗口——「已 launch 未上锁」的排队会话 state 仍在 IDLE
     *（2026-10-23 19:11:53 实测 0.63s 穿透），排队会话同样受取消树/串行锁影响，
     * 属破坏性重入面 → 一并计入忙态（isBusy 的 UI 语义保持原判不变）。
     */
    private fun sessionInFlight(): Boolean =
        _state.value != PetState.IDLE || sessionJob?.isActive == true

    // ── D-ROUTE-03：路由控制面订阅（生产唯一通道）──────────────────────────
    // UI/桌宠不再直调 startListening/sayText/abort——publish 请求事件、本引擎
    // 独占订阅处理（ADR-018 §通道唯一化）。探针面（Debug 豁免区）直调保留。

    private var routerJob: Job? = null

    /** 订阅路由控制面请求事件（AppEngines attach——引擎生命周期内独占收集） */
    fun subscribeRouter(scope: CoroutineScope) {
        routerJob?.cancel()
        routerJob = scope.launch {
            AppRouter.events.collect { ev -> handleRouterEvent(ev) }
        }
    }

    /** 请求事件处理（与零动方法同参直发——startListening/sayText/abort 语义不变） */
    private fun handleRouterEvent(ev: RouterEvent) {
        when (ev) {
            is RouterEvent.RequestSessionStart -> {
                // 收讫印章：AppRouter 是无 replay 的 SharedFlow——publish 侧日志
                // 只证「发过」，本条才证「收到并被消费」（pettap 探针第二判据）
                AppLog.i(TAG, "[Router] 收讫 RequestSessionStart")
                // D-ROUTE-03b 裁决一（路由收讫门）：忙态拒绝不开新会话。
                // 生产 tap 面忙态经 PetService 分流已是 RequestAbort（引擎防御第二道
                // 只覆盖探针/新调用方越过 tap 分流的直发面）；RequestAbort 恒放行。
                if (sessionInFlight()) {
                    AppLog.w(
                        TAG,
                        "[Router] RequestSessionStart 忙态拒绝" +
                            "（state=${_state.value} 排队=${sessionJob?.isActive == true}，在途会话受保护）",
                    )
                } else {
                    startListening()
                }
            }
            is RouterEvent.RequestTextSession -> {
                // sayText 忙态返回 false 被此处忽略面（受理回执语义在 ChatPage 前判）
                // → 忙态显式日志补可视化（B 轨登记的语义对齐面）
                if (sessionInFlight()) {
                    AppLog.w(TAG, "[Router] RequestTextSession 忙态拒绝（state=${_state.value}，受理面应已给 retry 提示）")
                }
                AppLog.i(TAG, "[Router] 收讫 RequestTextSession（len=${ev.text.length}）")
                sayText(ev.text)
            }
            is RouterEvent.RequestAbort -> {
                AppLog.i(TAG, "[Router] 收讫 RequestAbort")
                abort()
            }
            else -> Unit
        }
    }

    /** 对话历史快照（对话页展示/导出） */
    fun historySnapshot(): List<Turn> = history.toList()

    /** 聊天页快照（含音频；气泡 + ▶ 回放用） */
    fun chatSnapshot(): List<ChatEntry> = chatLog.toList()

    /**
     * 回填历史（进程重启后宿主从磁盘恢复 UI 历史，ADR-016 随想：记录不随进程死）。
     * 仅恢复文字/时间；audio 一律 null（音频不持久化，回放只对当轮有效）。
     * 调用只在引擎就绪后、任何会话启动前（宿主 init 回填路径），非线程安全期外。
     */
    fun restoreHistory(entries: List<ChatEntry>) {
        chatLog.clear()
        entries.forEach { chatLog.addLast(it) }
    }

    /** 聊天页发送文本：忙（录音/思考/说话）时拒绝，返回 false 供 UI 提示 */
    fun sayText(text: String): Boolean {
        if (_state.value != PetState.IDLE) return false
        startWithText(text)
        return true
    }

    /**
     * 回放某条聊天音频（气泡 ▶ 点击）。
     * 忙时拒绝避免与在途会话抢锁；回放期间置 SPEAKING（桌宠同步张嘴），完回 IDLE。
     *
     * DEF-8④ 双源解析：当轮内存面（entry.audio）优先；重启恢复条目
     * （audio=null 仅 [ChatEntry.audioFile]）→ lazy 读盘解码——
     * **播放的是持久化的缓存字节，不重新合成**（用户明确语义）。
     */
    fun replayChatAudio(index: Int): Boolean {
        val entry = chatLog.getOrNull(index) ?: return false
        if (_state.value != PetState.IDLE) return false
        scope.launch {
            sessionMutex.withLock {
                if (_state.value != PetState.IDLE) return@withLock   // 点击→等待间状态漂移复查
                val data: Pair<ShortArray, Int>? = entry.audio?.let { it to entry.sr }
                    ?: entry.audioFile?.let { audioStore.load(it) }
                if (data == null) {
                    AppLog.w(
                        TAG,
                        "聊天回放 #$index 音频源缺失（audio=${entry.audio?.size} " +
                            "audioFileLen=${entry.audioFile?.length ?: 0}）",
                    )
                    return@withLock
                }
                AppLog.i(
                    TAG,
                    "聊天回放 #$index ${data.first.size}样本@${data.second}" +
                        "（${"%.1f".format(data.first.size / data.second.toFloat())}s）",
                )
                setState(PetState.SPEAKING)
                player.requestFocus(context)
                // DEF-16 发声路由事件化：回放轮 origin=replay（用户显式点击）
                AppRouter.publish(RouterEvent.TtsSpoken("(回放 #$index)", "replay"))
                player.play(data.first, data.second)
                kotlinx.coroutines.delay(data.first.size * 1000L / data.second)
                player.stop()
                setState(PetState.IDLE)
            }
        }
        return true
    }

    /** 开始一轮对话。
     *
     * **互斥是必须的，不是优化**：实测 SIGSEGV 崩溃的直接原因。
     * 原实现只 `cancel()` 旧协程就立刻起新的，而 cancel 是协作式的 ——
     * 旧协程可能正在 `mic.read()` 或 `asr.finish()` 中途，稍后才真正退出。
     * 于是出现两个会话同时：
     *   - 跑 `SherpaAsrEngine`（同一批 sherpa 模型实例）
     *   - 录音线程互相抢麦克风
     * 崩溃现场正是 `Fatal signal 11 in tid (openmp_worker)`，
     * 且两条 `ASR 出字` 日志时间仅差 715ms、两次都成功 —— 证明确实并发。
     *
     * 现在用 [sessionMutex] 串行化：必须等上一轮**完全结束**才允许下一轮。
     */
    fun startListening(sink: SessionSink? = null, ephemeral: Boolean = false) {
        // D-ROUTE-03b 裁决一：非 IDLE 一律显式拒绝（原仅 SPEAKING 静默 return——
        // LISTENING/THINKING 穿透即cancel旧会话重入 = 18:34:41 异常链唯一来源；
        // 生产 tap 面忙态经 PetService 分流已是 RequestAbort，此处收探针/直调面）
        if (sessionInFlight()) {
            AppLog.w(
                TAG,
                "startListening 拒绝：会话在途（state=${_state.value} 排队=${sessionJob?.isActive == true}）" +
                    "——无破坏性重入（fail 口径，无静默回落）",
            )
            return
        }
        // D-ROUTE-03b 裁决二-2：cancel 前置置中止位——被取消旧会话的孤儿 LLM
        // 生产者（游离生产面）在下一 token 检查点退出，不再跑完一整轮解码
        llm?.abort()
        sessionJob?.cancel()
        sessionJob = scope.launch {
            // 与上一轮互斥：等它真正退出（含 mic.stop / ASR 收尾）
            sessionMutex.withLock { runSessionLocked(null, ephemeral, sink) }
        }
    }

    /**
     * 文本注入版对话（生产 petsay→PetService.startWithText 与聊天页 sayText 共用，
     * Debug 探针同路）：跳过录音/ASR，直接进 LLM → TTS → 播放。
     * 走的是与点击对话**完全相同**的引擎与会话逻辑。
     */
    fun startWithText(text: String) {
        // D-ROUTE-03b 裁决一：同 startListening 口径（原仅 SPEAKING 静默 return）
        if (sessionInFlight()) {
            AppLog.w(TAG, "startWithText 拒绝：会话在途（state=${_state.value}）——无破坏性重入")
            return
        }
        llm?.abort()
        sessionJob?.cancel()
        sessionJob = scope.launch {
            sessionMutex.withLock { runSessionLocked(InjectedSource.InjectedText(text)) }
        }
    }

    /**
     * 【D-QTTS-r2 步 1】注入会话第二入口（探针统一落点；N-2 双实例消除配套）。
     * 运行在调用方协程，持 [sessionMutex] 串行；播放中拒绝（同 startWithText 语义）。
     * 探针约定 `ephemeral=true`（勾选②：不写 chatLog / 不触发 persist）；
     * 事件出口由 [sink] 承载，null 时走生产回调（仅有意复用生产事件的调用方使用）。
     */
    suspend fun runSession(
        injected: InjectedSource,
        ephemeral: Boolean = false,
        sink: SessionSink? = null,
    ) {
        if (_state.value == PetState.SPEAKING) {
            AppLog.w(TAG, "SPEAKING 中拒绝注入会话（探针按 FAIL 口径，无静默回落）")
            return
        }
        sessionMutex.withLock { runSessionLocked(injected, ephemeral, sink) }
    }

    /** 判定说完后额外录制的尾部静音（给 zipformer 判断句子边界用） */
    private val TAIL_SILENCE_MS = 400L

    /**
     * 会话主循环（内部实现；调用方先持 [sessionMutex]）。
     *
     * @param injected 注入源（null=真实麦克风语音轨；InjectedText=文本直注入；
     *   InjectedPcm=16k PCM 直入 ASR）
     * @param ephemeral true=探针会话：prompt 上下文用局部空历史、不写引擎 [history]/[chatLog]
     *   （AppEngines persist 链由 sink 回调抑制共同截断，见 [SessionSink] KDoc / 裁决勾选②）
     * @param sink 会话事件出口；null=生产回调原路（语义零改变）
     */
    private suspend fun runSessionLocked(
        injected: InjectedSource? = null,
        ephemeral: Boolean = false,
        sink: SessionSink? = null,
    ) {
        val asrEngine = asr ?: run { setState(PetState.ERROR); return }
        val ttsEngine = tts ?: run { setState(PetState.ERROR); return }
        val llmPort = llm
        if (!isLite && llmPort == null) {
            setState(PetState.ERROR)
            return
        }
        // 会话级事件出口：探针会话换 sink；生产回调（含 AppEngines 状态桥/落盘链）抑制
        sessionSink = sink
        val sinkNow: SessionSink? = sink

        try {
            // —— Debug 注入路径：跳过录音与 ASR，直接用给定文本进入 LLM/TTS ——
            // 用于不依赖真人说话、复现「说话中但无声」这类现场问题（仅 Debug）。
            val text: String
            val recordedPcmSize: Int
            val recordedSpeechFrames: Int
            // 用户录音原声（仅语音路径有）：聊天页用户气泡 ▶ 回放（R-UI-7）
            var userPcm: ShortArray? = null
            if (injected is InjectedSource.InjectedText) {
                AppLog.i(TAG, "注入文本，跳过录音/ASR: ${LogPrivacy.textMeta(injected.text)}")
                text = injected.text
                recordedPcmSize = 0
                recordedSpeechFrames = 0
            } else if (injected is InjectedSource.InjectedPcm) {
                // —— 注入音频：跳过录音与 VAD 触发，直入 ASR（复刻原 InjectConv accept/finish 语义）——
                // 音源约定 16k 单声道；升采样在调用方完成（裁决勾选①：激励合成留在 wrapper 层）。
                if (injected.sampleRate != 16_000) {
                    AppLog.w(TAG, "注入采样率 ${injected.sampleRate}≠16000，按 16k 解读（调用方负责归一）")
                }
                AppLog.i(TAG, "注入音频（跳过录音/VAD）：${"%.2f".format(injected.pcm.size / 16000.0)}s")
                setState(PetState.LISTENING)
                recordBuf.clear()
                asrEngine.reset()
                val t0Inj = java.lang.System.currentTimeMillis()
                asrEngine.accept(injected.pcm)
                text = asrEngine.finish().trim()
                recordedPcmSize = injected.pcm.size
                recordedSpeechFrames = 0
                AppLog.i(TAG, "注入 ASR ${java.lang.System.currentTimeMillis() - t0Inj}ms → ${LogPrivacy.textMeta(text)}")
                if (text.isEmpty()) {
                    // 生产「ASR 空结果即回 IDLE，绝不进 LLM/TTS」的最终判据对注入音频同样生效
                    AppLog.w(TAG, "注入 ASR 空结果（激励音频未被识别，探针按 FAIL 口径）")
                    setState(PetState.IDLE)
                    return
                }
            } else {
                setState(PetState.LISTENING)
                asrEngine.reset()
                vad.reset()
                recordBuf.clear()

                // 阶段 1：录音直到静音 hold 结束
                //
                // 关键修正（实测缺陷）：原实现只在 `vad.isSpeech(frame)` 为真时
                // 才把帧放进 recordBuf，静音帧被丢弃。后果有二：
                //  1) 送给 ASR 的是**掐头去尾**的碎片，zipformer 缺了前后静音上下文，
                //     识别率明显下降；
                //  2) `recordBuf.isNotEmpty()` 实际含义变成「是否已检出语音」，
                //     但监视协程又用它判断「用户是否在说话」，两个语义混在一起很脆弱。
                //
                // 改为：**全程录音**，VAD 只用来判断「一句话何时说完」。
                // 这是标准的 push-to-talk 语义，也和注入门禁的行为一致。
                // 采集线程写、主协程读 —— 用 AtomicInteger 避免读到过期值，
                // 否则可能「明明录到了语音却判定为空」
                val startedMsForLog = java.lang.System.currentTimeMillis()
                val sawSpeechFlag = java.util.concurrent.atomic.AtomicBoolean(false)
                // 首次检出语音的时刻：采集线程写、监视协程读，需原子可见
                val firstSpeechAt = java.util.concurrent.atomic.AtomicLong(0)
                val speechCount = java.util.concurrent.atomic.AtomicInteger(0)
                // DEF-6 观测面：全窗帧峰值（录音诊断行——数字零帧 ROM input patch
                // 残留的直接可见量；底噪≈214/说话>1000，零帧≈0 一眼分辨）
                val peakMeter = java.util.concurrent.atomic.AtomicInteger(0)
                // DEF-7 零丢音（2026-10-26 用户需求「不漏掉所有对它说的话」）：
                // VAD 触到的帧 index（段切送 ASR 用——recordBuf 全量仍保留不丢）。
                val frameIdx = java.util.concurrent.atomic.AtomicInteger(0)
                val firstFrameIdx = java.util.concurrent.atomic.AtomicInteger(-1)
                val lastFrameIdx = java.util.concurrent.atomic.AtomicInteger(-1)
                val finished = kotlinx.coroutines.suspendCancellableCoroutine { cont ->
                    cont.invokeOnCancellation { mic.stop() }
                    val ok = mic.start { frame ->
                        // ArrayList 非线程安全：采集线程写、监视协程读.isNotEmpty()。
                        // 用 ConcurrentLinkedQueue 消除这个竞态。
                        recordBuf.add(frame)              // 无条件保留（含前后静音）
                        val fi = frameIdx.getAndIncrement()   // DEF-7：帧序号（段切用）
                        var pm = 0
                        for (v in frame) {
                            val a = kotlin.math.abs(v.toInt())
                            if (a > pm) pm = a
                        }
                        peakMeter.updateAndGet { if (pm > it) pm else it }
                        if (vad.isSpeech(frame)) {
                            if (sawSpeechFlag.compareAndSet(false, true)) {
                                firstSpeechAt.set(System.currentTimeMillis())
                                firstFrameIdx.set(fi)     // DEF-7：段切起点
                            }
                            lastFrameIdx.set(fi)          // DEF-7：段切终点（刷新式）
                            speechCount.incrementAndGet()
                        }
                    }
                    if (!ok) {
                        cont.resume(false) {}
                        return@suspendCancellableCoroutine
                    }
                    // 独立协程监视：检测到语音后，连续静音达到 hold 才算说完。
                    // 起音前给 1.2s 窗口，避免 VAD 尚未适应环境噪声时误判静音（实测踩过）。
                    var silentMs = 0
                    val startedMs = System.currentTimeMillis()
                    scope.launch {
                        while (cont.isActive) {
                            kotlinx.coroutines.delay(20)
                            silentMs = if (vad.isSpeechActive) 0 else silentMs + 20
                            val elapsed = System.currentTimeMillis() - startedMs
                            val spoke = sawSpeechFlag.get()

                            // 说完判定只在**检测到语音之后**才启动倒计时。
                            //
                            // 实测缺陷：原实现用 `elapsed >= 1200` 作为前提，
                            // 于是从开始录的第一秒就在累计 silentMs，
                            // 一旦用户起音晚于 1.2 秒，判定立刻满足 →
                            // 录音在 3.24 秒就结束，**首字被吃掉**，
                            // 表现就是用户反馈的「说话不完整」。
                            //
                            // 正确语义：以「首次检出语音」为计时起点，
                            // 之后连续静音 1500ms 才算说完（中文句中停顿常超过 1s）。
                            val sinceSpeechMs = if (spoke) System.currentTimeMillis() - firstSpeechAt.get() else 0
                            if (spoke && sinceSpeechMs >= 500 && silentMs >= 1500) {
                                // 判定说完后**再录一段尾部静音**再停。
                                //
                                // zipformer 需要尾部静音来确定句子边界；一刀切掉会让
                                // 最后一个字被截断，表现为「说话不完整 / ASR 空结果」。
                                // 实测：尾部补 400ms 后识别率明显改善。
                                val tailUntil = System.currentTimeMillis() + TAIL_SILENCE_MS
                                while (System.currentTimeMillis() < tailUntil && cont.isActive) {
                                    kotlinx.coroutines.delay(50)
                                }
                                cont.resume(true) {}
                                return@launch
                            }
                            // DEF-7（2026-10-26 零丢音深化）：原 8s 无语音提前放弃——
                            // 与「不漏掉所有对它说的话」相抵触：低声/长句/慢开口会被
                            // 8s 截断丢弃。改为只有 20s 硬上限一个放弃点（且 recordBuf
                            // 非空仍送 ASR——见收窗末端判据合一）；VAD 漏检轮不再有
                            // 「半路 lost window」形态。空窗循环由 SessionEnded 面续听。
                            if (elapsed >= 20_000) {          // 硬上限 20s
                                cont.resume(spoke) {}
                                return@launch
                            }
                            // 首字保护：即使检测到语音，也先录满 1.5s，
                            // 避免「刚说出第一个字就判定静音」的截断
                            if (spoke && elapsed >= 1500 && sinceSpeechMs >= 500 && silentMs >= 1500) {
                                cont.resume(true) {}
                                return@launch
                            }
                        }
                    }
                }
                mic.stop()
                val sawSpeech = sawSpeechFlag.get()
                val speechFrames = speechCount.get()
                AppLog.i(
                    TAG,
                    "录音诊断: 时长=${"%.2f".format(recordBuf.totalSamples / 16000.0)}s " +
                        "首音延迟=${firstSpeechAt.get().let { if (it == 0L) -1 else it - startedMsForLog }}ms " +
                        "语音帧=$speechFrames/总帧=${recordBuf.size} 峰值=${peakMeter.get()}",
                )
                if (recordBuf.isEmpty()) {
                    AppLog.w(
                        TAG,
                        "收窗放弃（recordBuf 空 finished=$finished peak=${peakMeter.get()}）",
                    )
                    setState(PetState.IDLE)
                    // F-16 连续对话 v2/v3：空窗/异常收窗同样发布收束（续听循环由
                    // PetService 读路由表设置态裁决；探针轮不发布）。
                    if (!ephemeral) {
                        AppRouter.publish(RouterEvent.SessionEnded(null))
                    }
                    return
                }
                // DEF-7（2026-10-26 零丢音深化）判据合一：旧版「!sawSpeech → 直接
                // 丢弃 recordBuf」丢整窗（低声长句/基底污染段全被扔掉）；v3 初版
                // 误把 finished=false（=20s 无语音收窗）也当放弃——自动验证实抓。
                // 现定义唯一收窗放弃条件 = recordBuf 为空（mic 启动失败级故障）；
                // 「无语音收窗（finished=false recordBuf 非空）」照走 ASR——
                // 「有没有听到话」唯一判据 = 识别结果空否（下方 text.isEmpty 终门）。
                // VAD 的两个剩余职责：段切与「说完」计时。

            // 阶段 2：ASR（DEF-7 段切：recordBuf 全量保留，送识别的是裁窗段）
            val allFrames = recordBuf.toList()
            val fIdx = firstFrameIdx.get()
            val lIdx = lastFrameIdx.get()
            // VAD 触过语音 → [首轮-20帧(400ms), 末轮+40帧(800ms)] 上下文裁窗送 ASR：
            // 免整窗 9s+ 静音把 zipformer 解码带漂（[你们还附落了] 类错串实测定罪）；
            // 未触语音（全窗静音/低声）→ 整窗直送（ASR 空结果=最终门的既有兜底）。
            val segStart = if (fIdx >= 0) (fIdx - 20).coerceAtLeast(0) else 0
            val segEnd = if (lIdx >= 0) (lIdx + 41).coerceAtMost(allFrames.size) else allFrames.size
            val frames = allFrames.subList(segStart, segEnd)
            val pcm = ShortArray(frames.sumOf { it.size })
            var off = 0
            for (f in frames) { f.copyInto(pcm, off); off += f.size }
            recordBuf.clear()
            AppLog.i(
                TAG,
                "段切送ASR: 帧[$segStart..$segEnd) 共${frames.size}/${allFrames.size} " +
                    "(送${"%.2f".format(pcm.size / 16000.0)}s)",
            )

            asrEngine.accept(pcm)
            text = asrEngine.finish().trim()
            recordedPcmSize = pcm.size
            recordedSpeechFrames = speechFrames
            userPcm = pcm

            // 能量 VAD 在本机无法区分人声与环境声（见 EnergyVad 类注释），
            // 因此**最终判据放在这里**：识别不出内容就立即回 IDLE，
            // 绝不进入 LLM/TTS。这样「多触发」只浪费一次 ASR（约 400ms），
            // 不会产生错误回答或异常播放。
            if (text.isEmpty()) {
                // 空结果时把电平打出来：区分「没录到声音」与「录到了但识别不出」
                var peak = 0
                for (v in pcm) { val a = kotlin.math.abs(v.toInt()); if (a > peak) peak = a }
                var acc = 0.0
                for (v in pcm) acc += v.toDouble() * v.toDouble()
                val rms = kotlin.math.sqrt(acc / pcm.size)
                AppLog.w(
                    TAG,
                    "ASR 空结果：${pcm.size}采样(${"%.2f".format(pcm.size / 16000.0)}s) " +
                        "peak=$peak rms=${"%.1f".format(rms)} 语音帧=$speechFrames",
                )
                setState(PetState.IDLE)
                // DEF-7 零丢音：「录到了但没识别出」不再静默断链——同发布收束，
                // 开关开=继续回听（低声/口音识别失败轮不终止对话循环）。
                if (!ephemeral) {
                    AppRouter.publish(RouterEvent.SessionEnded(null))
                }
                return
            }
            }

            val heardSink = sinkNow
            if (heardSink != null) heardSink.onHeard(text) else onHeard(text)
            val audioMeta = if (injected == null)
                "${"%.2f".format(recordedPcmSize / 16000.0)}s 语音帧=$recordedSpeechFrames"
            else "注入"
            AppLog.i(TAG, "识别: ${LogPrivacy.textMeta(text)} ($audioMeta)")

            // DEF-13（2026-10-27 用户实报「我没有跟他说话，他一直说」——无限自动循环）：
            // 病链（19:33-19:40 八连轮铁证）：静音 20s 窗 VAD 语音帧=0（用户全程
            // 沉默，Silero 连一个人声帧都没捕到）→ 整窗纯噪声/静音直送 zipformer
            // → **静默幻觉出词**（「喂岛」「你的假期过得怎么样」「IS CHOOSE IS
            // CHOICE IS VIRTUES」——zipformer 长窗静音 inner state 漂移，对话
            // 先验硬编故事）→ 幻觉被当真实用户轮 → LLM+TTS 它开口 → 回 IDLE
            // → 续听循环 20s 再幻觉 → **每 40-50s 自动说一句，用户全程零输入**。
            // 判据收严为**0 帧全拦**（不论长度语种）：VAD 0 帧=系统完全没听到
            // 任何人声——此时 ASR 出的任何词都是无本之木；「低声长句」防御
            // 保留在 sawSpeech=true（VAD 至少触过帧）的轮上，0 帧轮无此对象
            // （19:37 对照轮：用户真出声时 VAD 触发 137 帧——VAD 灵敏度实测
            // 足够，0 帧可判「真无声」）。静音轮不进对话链=桌宠保持沉默直到
            // 真有人声。探针注入轮豁免（injected==null 才判定——注入无 VAD 帧）。
            //
            // DEF-15 判据扩（2026-10-27 用户「答非所问/语音识别差」实弹）：
            // 21:54:20 实测语音帧=8/1001（=0.16s 底噪）却解出「不能与」→ 它
            // 答了「你好呀，我能和你聊聊天吗？」——0 帧门放过了 8 帧噪声轮。
            // 3 字以上正常语句至少 0.4s 语音，0.16s 不可能是有意义内容；故门
            // 抬到 [MIN_SPEECH_FRAMES]=16 帧（0.32s）：更短=底噪/咳嗽/桌面震动，
            // 一律按噪声丢弃（零出声、续听）。0 帧是特例，无需另判。
            if (injected == null && recordedSpeechFrames < MIN_SPEECH_FRAMES) {
                AppLog.w(
                    TAG,
                    "ASR 幻觉轮拦截: VAD 语音帧=$recordedSpeechFrames < $MIN_SPEECH_FRAMES" +
                        "（有效人声不足 0.32s）却识别出 ${LogPrivacy.textMeta(text)}（噪声幻觉，不进对话链，续听）",
                )
                setState(PetState.IDLE)
                if (!ephemeral) {
                    AppRouter.publish(RouterEvent.SessionEnded(null))
                }
                return
            }

            // DEF-13b（2026-10-27 用户硬约束「确保不要把他自己说的输入到 LLM」）：
            // 自我回声环拦截——桌宠自己的 TTS 播放声经扬声器外放被麦克风录进
            // 下窗（SessionEnded→400ms 续听；扬声器余音/房间混响时限），VAD 触帧
            // 是真实声音（静音拦拦不住）、ASR 对清晰 Kokoro 声识别率极高——识别
            // 结果≈它自己的台词 → 被当用户轮喂 LLM → 它回自己的话 → 无穷。
            // 判据：识别文本与 prompt 记忆里最后一轮 assistant 台词的最长公共
            // 子串 ≥6 字符 → 判回声，丢弃，续听。（含 TTS 半句尾段被录的变体。
            // 幻觉轮拦不到这里的「真声触帧」类——本判据是内容级补充。）
            if (injected == null && !ephemeral) {
                val lastAssistant = history.toList().lastOrNull { it.role == Turn.Role.ASSISTANT }?.text?.trim()
                if (lastAssistant != null && lastAssistant.length >= 6 && text.length >= 6) {
                    val lcs = echoLcs(lastAssistant, text)
                    if (lcs >= 6) {
                        AppLog.w(
                            TAG,
                            "回声轮拦截: 识别 ${LogPrivacy.textMeta(text)} 与上轮台词最长公共子串=$lcs 字（机自声回环，不进对话链，续听）",
                        )
                        setState(PetState.IDLE)
                        if (!ephemeral) {
                            AppRouter.publish(RouterEvent.SessionEnded(null))
                        }
                        return
                    }
                }
            }

            // 阶段 3：LLM 流式生成 + 句级 TTS 流水线
            setState(PetState.THINKING)
            val sentences = Channel<String>(Channel.BUFFERED)
            val llmText = StringBuilder()
            // 每句合成结果按序收集：回放 = 整段拼接（R-UI-7 语音同步）
            val turnAudio = ArrayList<Pair<ShortArray, Int>>(16)

            // r7 输出语言判定（D-QTTS-r7）：text 此刻已终值——
            // 文字=原始 string 首部 / 语音=ASR finish() 最终文本首部（中间结果不参与）；
            // 首部 10 code point → zh/en，无可判回退 lastDialogLanguage，最终兜底 "en"。
            // ephemeral 探针同样注入 marker（探针验收语料走本路径），但**不**回写回退态。
            val turnLang = detectInputLanguage(text, AppEngines.lastDialogLanguage)
            AppLog.i(TAG, "turnLang=$turnLang (lastDialog=${AppEngines.lastDialogLanguage})")
            // r7 per-turn TTS 音色（裁决二-5）：turn 内所有句子固定 sid——
            // zh→Kokoro 中文女声(47)、en→Kokoro 英文女声(0)；整轮恒定（句内混字符不再翻转）
            // r7 per-turn sid（裁决二-5）+ D-ROUTE-01：sid 语义内聚路由表（entry.sidFor）。
            // 引擎未声明该语种 → sid=null → 引擎内建 resolveSid/default 兜底；
            // turn 内恒定（句内混字符不再翻转）。r9 判据线：Kokoro zh=47 / en=0。
            // DEF-21（用户「设置添加音色设置」）：用户显式选择优先于路由表默认；
            // Prefs 未设置返回 -1 → 回落 entry.sidFor（默认值事实源仍在路由表）。
            val userSid = Prefs.ttsSid(context, turnLang).takeIf { it >= 0 }
            val turnSid: Int? = userSid ?: ttsEntry?.sidFor?.get(turnLang)

            // D-ROUTE-03b 裁决二-1：synthJob/playJob 挂 session 树（原 scope.launch=游离
            // 树外——sessionJob.cancel 达不到，取消后整句合成/播放孤儿续跑）；
            // 变更点：launch 显式以当前会话协程的 Job 为父（取 currentCoroutineContext），
            // 任务/分发器继承 scope 不变；native 句级合成中不可中断属既有边界
            //（打断声面由 abort() 的 player.stop 兜底，句间挂起点即时生效）。
            val parentJob = requireNotNull(
                kotlinx.coroutines.currentCoroutineContext().get(kotlinx.coroutines.Job),
            ) { "runSessionLocked 必须运行在会话协程内（缺失父 Job）" }

            // DEF-8②③（2026-10-26 用户实测「答 7 字只播 2/5 字、多播放几个就播放不了」
            // 时间线定罪）：18:10 噪音轮 = 句1 合成 4.2s + 播 0.74s + 句2 合成 7.8s
            // （Kokoro RTF≈5.7 超实时 5.7 倍）＝12.8s 断流。旧版单协程「合成→播完→
            // 才合成下一句」，句间 gap＝整段合成时长。
            // 改造：合成/播放解耦流水线——
            //   sentences ─(synthJob 逐句合成)─> pcmQueue ─(playJob 按序播放)─> 扬声器
            // 句 N 播放期间并行预取句 N+1；pcmQueue 容量 8 + DROP_OLDEST：积压超限
            // 淘汰最旧句（用户诉求「排队时间过长的就抛弃」）。
            // turnAudio 按播放序收集 ＝ 语音回放顺序不变。
            val pcmQueue = kotlinx.coroutines.channels.Channel<Triple<String, ShortArray, Int>>(
                capacity = 8,
                onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
            )
            val synthJob = scope.launch(parentJob) {
                var n = 0
                for (sentence in sentences) {
                    if (sentence.isBlank()) continue
                    n++
                    // onSentence 在合成开始前：PetLoop 006a 测量窗（onSentence→首块
                    // onTtsChunk = 合成窗）语义保持
                    sinkNow?.onSentence(sentence)
                    val t0 = System.nanoTime()
                    val piece = synthesizeOnly(ttsEngine, rawTts, sentence, turnSid)
                    val synthMs = (System.nanoTime() - t0) / 1_000_000
                    if (piece == null) continue
                    AppLog.i(
                        TAG,
                        "TTS句$n: ${LogPrivacy.textMeta(sentence)} 合成=${synthMs}ms " +
                            "音频=${piece.first.size * 1000L / piece.second}ms",
                    )
                    pcmQueue.trySend(Triple(sentence, piece.first, piece.second))
                }
                pcmQueue.close()
            }
            val playJob = scope.launch(parentJob) {
                for ((sentence, pcm, sr) in pcmQueue) {
                    // DEF-18 模板句播放门（2026-10-27 前两轮工作失败研究）：
                    // 0.5B 对短/乱输入的产出空间已封闭成模板集（「嗯，有什么
                    // 想聊的吗？」「你这么说，我明白了。」「你这样说话，我
                    // 理解了。」）——persona 劝告只能换词汇皮，结构不变（echo+
                    // 填充尾）。确定性后处理才是钉子：短句（≤24 字）命中模板
                    // 短语 → **不播不收集零出声**（合成浪费可接受）；chatLog
                    // 文本照记（审计面=LLM 返回物证），history 侧断链见下方
                    // systemClarify 子串扩展。TTS 已合成但不出声、不发
                    // TtsSpoken（出声面归零——`grep TtsSpoken` 无该轮）。
                    if (CannedTemplateGate.isCanned(sentence)) {
                        AppLog.w(
                            TAG,
                            "[TemplateGate] 模板句拦截（不播）: ${LogPrivacy.textMeta(sentence)}",
                        )
                        continue
                    }
                    setState(PetState.SPEAKING)
                    player.requestFocus(context)
                    // DEF-16 发声路由事件化：每句出声带权威归因（llm/system）——
                    // 「乱说/自言自语」主诉的事件流倒查面（RouterEvent 流可
                    // 审计每一句的文本来源，不再依赖零散打点对齐）。
                    // DEF-17：系统句以语义子串归因（兜底/澄清句族已全部退役——
                    // 此处保留子串判定作历史数据/LLM 变体的防御面，正常 LLM 流
                    // 的长句不会命中）。
                    val ttsOrigin = if (sentence.length <= 32 && (
                        "走神" in sentence || "没听清" in sentence ||
                            "听不清" in sentence || "ask me again" in sentence
                        )
                    ) "system" else "llm"
                    AppLog.i(TAG, "[TtsSpoken] origin=$ttsOrigin ${LogPrivacy.textMeta(sentence)}")
                    AppRouter.publish(RouterEvent.TtsSpoken(sentence, ttsOrigin))
                    try {
                        sinkNow?.onTtsChunk(pcm, sr)   // 门禁 tap：先于播放
                        player.play(pcm, sr)
                        kotlinx.coroutines.delay(pcm.size * 1000L / sr)
                    } finally {
                        player.stop()
                        player.releaseFocus(context)
                    }
                    turnAudio.add(pcm to sr)
                }
            }

            val splitter = com.naoacrtoc.core.pipeline.SentenceSplitter()
            // ephemeral（探针，勾选②）：局部丢弃式 history——prompt 上下文为空，
            // 不挂引擎轮记忆，对齐原 InjectConv/PetLoop 每问空历史语义
            val hist: List<Turn> = if (ephemeral) emptyList() else history.toList()
            val p = prompt.build(text, hist, turnLang)
            // LlamaBridge 的 token 回调非挂起 → 这里用收集式，逐句处理
                // DEF-14 单字假轮静默门（2026-10-27 用户两轮实报：「他在乱说，
                // 肯定不是发送到 LLM 返回的东西」→「他自言自语」——20:39-48
                // 三轮 echo 实测（昨天版本）：「咳，我听清了」「哈，我听到你了」
                // 「新页，我听清了」的进链源头=用户咳嗽/呼气等短发声被 ASR 低
                // 置信解码成 ≤2 字假词（触帧 59/61≠0 帧——0 帧刀管不了），LLM
                // 忠实环绕假词复读 → 体感「没人说话它自己开口」。
                // 首刀（澄清句直送 TTS）被用户判「仍乱说」——澄清句也是「它
                // 开口」：用户语义=**我不说话它就不许出声**。故改静默丢弃：
                // chatLog 不记假文本（text=ASR 编的假词，记了=记录里又多一个
                // 「不是他说的词」——DEF-13c 主诉原样复发）；user WAV 照落盘
                // （DEF-7 零丢音语义：原件在，假词不服记录）。0.5B 单字轮输出
                // 不可依赖已实证——跳 LLM。
                //
                // DEF-18 判据扩（2026-10-27「深入研究之前工作的失败」）：首版
                // 判据带 `recordedSpeechFrames < 60`，实测 21:26-39 七轮里
                // 「哦/啊/嗯（2.84s 帧=82）」等**真语气词**帧≥60 全部放行 →
                // 0.5B 对语气词只剩模板句（「嗯，有什么想聊的吗？」「你这样
                // 说话，我理解了。」）——用户语义「不要一直说」＝语气词轮
                // **也不该回应**。故删帧数门槛：全部 ≤2 字轮一律静默（帧数只
                // 留在日志面做诊断）。injected（探针显式注入）不受此门约束。
                if (injected == null && text.trim().length <= 2) {
                    AppLog.w(
                        TAG,
                        "单字假轮静默门: ${LogPrivacy.textMeta(text)}（语音帧=$recordedSpeechFrames）→ 丢弃不回应（续听）",
                    )
                    // 已 launch 的 synthJob/playJob 悬挂防漏：关闭句通道让消费
                    // 协程的 for 循环体正常退出（空通道 close → loop 尽 → pcmQueue
                    // close → playJob 尽）。joinAll 后 chatLog 无新增、TTS 零出声。
                    sentences.close()
                    kotlinx.coroutines.joinAll(synthJob, playJob)
                    setState(PetState.IDLE)
                    if (!ephemeral) {
                        AppRouter.publish(RouterEvent.SessionEnded(null))
                    }
                    return
                }
                val consume: suspend (String) -> Unit = { token ->
                    llmText.append(token)
                    splitter.push(token)?.let { sentences.trySend(it) }
                }
                val answer = if (isLite) {
                    val reply = LiteReplies.reply(text, turnLang)
                    consume(reply)
                    reply
                } else {
                    requireNotNull(llmPort).chat(text, hist, p).collect { consume(it) }
                }
                splitter.finish()?.let { sentences.trySend(it) }

            // DEF-17（2026-10-27 用户指令「删除 LLM 空时兜底句」）：空轮=静默。
            // 旧策略（DEF-12）：空 → 走神句「我刚才走神啦…」兜底朗读——是用户
            // 在 DEF-16 审计里判「乱说」时 origin=system 的唯一非 LLM 出声暗道；
            // 「零自说」语义最终收敛（DEF-14 同判：澄清句也是开口）=模型空转
            // 宁可沉默。空轮处理：chatLog 记 user（零丢输入）+ history 记 user
            //（下轮 LLM 看得到你刚问过什么）+ 零 TTS + SessionEnded 续听；
            // lastDialogLanguage 不回写（r7 裁决：仅成功回答回写）。
            if (answer.isBlank()) {
                AppLog.w(TAG, "LLM 空轮（重试 3 次仍空）→ 静默不回应（续听）")
                sentences.close()
                kotlinx.coroutines.joinAll(synthJob, playJob)
                if (!ephemeral) {
                    val userAudioFile = userPcm?.takeIf { it.isNotEmpty() }
                        ?.let { audioStore.save(it, 16000, "user", System.currentTimeMillis()) }
                    chatLog.addLast(
                        ChatEntry(
                            Turn.Role.USER, text,
                            userPcm?.takeIf { it.isNotEmpty() }, 16000,
                            System.currentTimeMillis(),
                            userAudioFile,
                        ),
                    )
                    history.addLast(Turn(Turn.Role.USER, text))
                    AppRouter.publish(
                        RouterEvent.SessionDone(
                            asrMs = -1, answerLen = 0, audioBytes = 0, sentences = 0,
                        ),
                    )
                    sinkNow?.onDone(true)
                }
                setState(PetState.IDLE)
                if (!ephemeral) {
                    AppRouter.publish(RouterEvent.SessionEnded(turnLang))
                }
                return
            }
            val finalAnswer = answer

            // DEF-8① 三方对照打点：answer 全文 ↔ 各「TTS句n」日志 ↔ 聊天页显示。
            // 「声音里有很多文本没有的词」差集一眼定罪（splitter 丢句 / TTS 念词 /
            // 引擎伪影 / 兜底意外入队）。
            AppLog.i(TAG, "答案长度: ${finalAnswer.length}字")

            // DEF-8：synthJob 消费完 sentences 后关闭播放队列（EOS），双协程齐退出。
            sentences.close()
            kotlinx.coroutines.joinAll(synthJob, playJob)

            // —— 聊天页同步（R-UI-7）：文字与音频一并入 chatLog ——
            val assistantAudio = run {
                val sr = turnAudio.firstOrNull()?.second ?: 16000
                if (turnAudio.isEmpty()) null
                else ShortArray(turnAudio.sumOf { it.first.size }).also { out ->
                    var off = 0
                    for ((pcmA, _) in turnAudio) { pcmA.copyInto(out, off); off += pcmA.size }
                } to sr
            }
            // —— 聊天页同步（R-UI-7）：文字与音频一并入 chatLog（ephemeral 探针整段跳过，勾选②）——
            if (!ephemeral) {
                // DEF-8④（用户「对话时播放的声音保存，点播放时就播放对应的，
                // 不重复转换」）：轮音频**立即落 WAV**（回复 ≈60KB / 收音窗 ≈640KB，
                // 顺序写毫秒级）；JSON 只记文件名键——重启恢复条目 audio=null 但
                // audioFile 非空 → ▶ 照显，点击 lazy 解码播放**缓存字节**、不重跑 TTS。
                val userAudioFile = userPcm?.takeIf { it.isNotEmpty() }
                    ?.let { audioStore.save(it, 16000, "user", System.currentTimeMillis()) }
                val assistantAudioFile = assistantAudio?.first?.takeIf { it.isNotEmpty() }
                    ?.let { audioStore.save(it, assistantAudio.second, "model", System.currentTimeMillis()) }
                chatLog.addLast(
                    ChatEntry(
                        Turn.Role.USER, text,
                        userPcm?.takeIf { it.isNotEmpty() }, 16000,
                        System.currentTimeMillis(),
                        userAudioFile,
                    ),
                )
                chatLog.addLast(
                    ChatEntry(
                        Turn.Role.ASSISTANT, finalAnswer,
                        assistantAudio?.first, assistantAudio?.second ?: 16000,
                        System.currentTimeMillis(),
                        assistantAudioFile,
                    ),
                )
                // 上限 50 淘汰语义内置 BoundedHistory（D-ROUTE-02）；孤儿文件由
                // AppEngines.persist 侧 prune 面清扫（淘汰时/落盘时）
            }

            val answerSink = sinkNow
            if (answerSink != null) answerSink.onAnswer(finalAnswer) else onAnswer(finalAnswer)
            if (!ephemeral) {
                history.addLast(Turn(Turn.Role.USER, text))
                // DEF-11 断链点（2026-10-27 判定）：走神兜底稿**不进 prompt 记忆**
                // （chatLog 照记，聊天页显示不受影响）。实证：兜底稿入 history →
                // 历史逐渐烧成「走神稿+ASR 碎片」→ 每轮生成首采样即 EOS → 兜底
                // 再入 history 自强化死循环（18:56 起连发走神句，重启才暂时恢复）。
                // 用户轮保留（零丢输入——下轮模型仍看得到用户问过什么）。
                // DEF-14 断链扩展（2026-10-27 实弹「几轮正常对话就有问题，最后
                // 说什么都说没听清」）：21:05-09 chatLog 五连「我没听清，再说
                // 一遍好吗？」——LLM 自己写的变体（用户原话多一个「我」字）逃过
                // == CLARIFY_ANSWER 常量断链进 prompt 记忆 → history 全是同句
                // → 复读自强化（DEF-11 家族第二弧）。从「==常量」改为语义子串
                // +≤32 字短句上限：正常运行答文长、含「没听清」不受误伤。
                val systemClarify = finalAnswer.length <= 32 && (
                    finalAnswer.contains("没听清") ||
                        finalAnswer.contains("听不清") ||
                        finalAnswer.contains("走神") ||
                        finalAnswer.contains("ask me again") ||
                        finalAnswer.contains("spaced out") ||
                        // DEF-18 断链扩展：0.5B 模板迁移后的换皮句（播放门
                        // CannedTemplateGate 同判据——不出声者也不进 prompt
                        // 记忆，否则 history 又烧成模板集→下轮继续模板，自强化）。
                        CannedTemplateGate.isCanned(finalAnswer)
                    )
                if (!systemClarify) {
                    history.addLast(Turn(Turn.Role.ASSISTANT, finalAnswer))
                }
                // 上限 8 轮淘汰语义内置 BoundedHistory（D-ROUTE-02）
            }

            // D-ROUTE-02：会话收尾事件广播（观测面——PETLOOP_DONE/桌宠/UI 同源可订阅）
            AppRouter.publish(
                RouterEvent.SessionDone(
                    asrMs = -1,   // 局部面不可得——PetLoop 自身统计（路卡文档注记）
                    answerLen = finalAnswer.length,
                    audioBytes = (assistantAudio?.first?.size ?: 0) * 2,
                    sentences = turnAudio.size,
                ),
            )
            sinkNow?.onDone(true)
            // r7 回退态更新（裁决二-3）：仅生产会话成功收尾后回写；
            // ephemeral 探针 / catch/onDone(false) 路径一律不更新。
            if (!ephemeral) AppEngines.lastDialogLanguage = turnLang
            setState(PetState.IDLE)
            if (!ephemeral) {
                // F-16 连续对话循环（连续语音对话设置）：生产轮收束发布，
                // PetService 订阅后依勾选重发 RequestSessionStart（跳变经路由）
                AppRouter.publish(RouterEvent.SessionEnded(turnLang))
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            // D-ROUTE-03b 裁决二-3：取消必须重抛（原吞取消→协程伪正常收束→
            // setState(ERROR) 假态 + finally 在已取消上下文跑 kvTrim 必抛——
            // 18:34:41「会话异常 JobCancellationException + KV 清理失败」）。
            // 状态由 caller/start 者或 abort 面接管，本路径不再碰状态。
            AppLog.i(TAG, "会话被取消（打断/拒绝重入收尾）——状态由 caller 接管")
            throw e
        } catch (e: Throwable) {
            AppLog.e(TAG, "会话异常: code=${LogPrivacy.errorCode(e)}")
            sinkNow?.onDone(false)
            setState(PetState.ERROR)
        } finally {
            // 会话级 sink 只在会话窗口内有效（sessions 由 sessionMutex 串行）
            // KV-SEQ-01 R2：会话结束清 turn/生成段、仅保留 persona 前缀；
            // 失败不阻塞状态收尾（探针/生产路径一致性清理）
            runCatching { llm?.kvTrimToPrefix() }
                .onSuccess { AppLog.i(TAG, "会话结束 KV 清理：仅保留 persona 前缀") }
                .onFailure { AppLog.w(TAG, "会话结束 KV 清理失败（不阻塞收尾）: code=${LogPrivacy.errorCode(it)}") }
            sessionSink = null
        }
    }

    /**
     * 流式合成并播放：首块音频一到就开始播（F-11）。
     * rawTts 为空时回退到阻塞式播放。
     */
    /**
     * 合成并播放一句回答（STATIC 模式：整句合成 → 一次性播放）。
     *
     * ## 为什么不用流式首播（实测 2026-10-19 一加5T）
     *  AudioTrack「play() 后立即/稍后写数据 + 缓冲非满」的流式轨道,
     *  在该机 AudioFlinger 会以 **BUFFER TIMEOUT** 被踢出活跃列表
     *  （AudioFlinger: BUFFER TIMEOUT: remove(N) from active list），
     *  播放头恒 0 → 用户整个句无声。已验证：
     *   - STATIC（先写满缓冲再 play）在本机所有姿势下物理发声；
     *   - STREAM 停滞率在生产姿势（后台+悬浮窗）接近 100%。
     *  代价 = 每句等合成完成再播（首音频延迟 +0.5~1s），可靠性换取。
     */
    /**
     * 句合成-only（DEF-8② 流水线化拆分：只合成，不播放）。
     *
     * 播放面（requestFocus / onTtsChunk / play / delay / stop / releaseFocus）
     * 已移至 playJob——见 [runSessionLocked] 内流水线注释。
     *
     * @param engine TTS 引擎（Kokoro 档走 engine.synthesize）
     * @param raw 流式通道（引擎实现 SpeechRouter.StreamingCapableTts 能力面，VITS 档）
     * @param sentence 本句文本
     * @param turnSid r7 per-turn 音色（裁决二-5），null=引擎内建 resolveSid 兜底
     * @return (pcm, sampleRate)；空音频合成失败返回 null
     */
    private suspend fun synthesizeOnly(
        engine: TtsEngine,
        raw: com.k2fsa.sherpa.onnx.OfflineTts?,
        sentence: String,
        turnSid: Int? = null,
    ): Pair<ShortArray, Int>? = withContext(Dispatchers.IO) {
        try {
            // D-ROUTE-01：raw 流式通道 = 引擎实现 SpeechRouter.StreamingCapableTts 的能力面
            // （rawTts 非 null ⟺ 可流式）；原「engine is SherpaVitsTtsEngine」instanceof 特判拆除。
            // 现役唯一可流式实现 = VITS（rawSr 起点为其 8k，chunk 回调内按引擎真实 sr 重置）。
            if (raw != null) {
                val chunks = ArrayList<ShortArray>(16)
                var rawSr = SherpaVitsTtsEngine.SAMPLE_RATE
                val outSr = if (rawSr <= 16000) 16000 else rawSr
                StreamingSynthesizer(raw).synthesize(
                    text = sentence,
                    sid = 0,
                    speed = 1.0f,
                    onFirstChunk = { chunk, sr ->
                        rawSr = sr
                        chunks.add(toShort(com.naoacrtoc.core.util.PcmResample.linearFloat(chunk, sr, outSr)))
                    },
                    onChunk = { chunk, sr ->
                        chunks.add(toShort(com.naoacrtoc.core.util.PcmResample.linearFloat(chunk, sr, outSr)))
                    },
                )
                val merged = mergeShort(chunks)
                if (merged.isEmpty()) {
                    AppLog.w(TAG, "TTS 返回空音频: ${LogPrivacy.textMeta(sentence)}")
                    return@withContext null
                }
                AppLog.i(TAG, "TTS 合成完成: ${merged.size}样本 @$outSr")
                merged to outSr
            } else {
                // r7 per-turn sid（裁决二-5）：turnLang 驱动整轮固定音色——sid 由路由表
                // entry.sidFor 承载（调用方已查），引擎未声明语种时为 null → 引擎内建
                // resolveSid（Kokoro 按文本语种自判）/ VITS 默认 sid 兜底，**择档结构零变化**。
                val sidHint = turnSid
                val pcm = engine.synthesize(sentence, sidHint?.toString())
                val rawSr = sampleRateOf(engine)
                val outSr = if (rawSr <= 16000) 16000 else rawSr
                val up = com.naoacrtoc.core.util.PcmResample.linearShort(pcm, rawSr, outSr)
                up to outSr
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            // 取消必须传播：原版被下一行 Throwable 吞成 null——abort 时静默丢句
            throw e
        } catch (e: Throwable) {
            AppLog.e(TAG, "TTS 失败: code=${LogPrivacy.errorCode(e)}")
            null
        }
    }


    private fun toShort(f: FloatArray): ShortArray {
        var peak = 0f
        for (v in f) { val a = kotlin.math.abs(v); if (a > peak) peak = a }
        val gain = if (peak > 0f) 0.95f / peak else 1f
        return ShortArray(f.size) {
            (f[it] * gain * 32767f).toInt().coerceIn(-32768, 32767).toShort()
        }
    }

    /** 多块 PCM 拼接（STATIC 全句播放用） */
    private fun mergeShort(chunks: List<ShortArray>): ShortArray {
        val total = chunks.sumOf { it.size }
        if (total == 0) return ShortArray(0)
        val out = ShortArray(total)
        var off = 0
        for (c in chunks) { c.copyInto(out, off); off += c.size }
        return out
    }

    // D-ROUTE-01：采样率查询走能力声明（引擎如实承诺），原两引擎 instanceof 特判拆除
    /**
     * 音色试听（DEF-21）：用**现役已装载**的 TTS 引擎合成一句并播放。
     *
     * 并发边界（必须，非优化）：sherpa TTS 单引擎不可并发合成——连续对话开启
     * 时引擎几乎一直有在途会话（20s 录音窗），若试听直接 `synthesize`，会与
     * 会话的句级 TTS 抢同一份 native 引擎（= 既有 ASR 并发 SIGSEGV 同型风险）。
     * 故试听**先静默打断在途会话**（不发布 SessionEnded——否则 1.5s 后续听
     * 会把外放的试听声录进 ASR），持 [sessionMutex] 合成+播放，结束后再把
     * 相位**接回去**（连续对话=视为一轮收束，触发 1.5s 后续听）。
     *
     * 边界：纯试听面——不写 chatLog、不发 `TtsSpoken`、不进对话链。
     * 返回 false 表示未就绪/合成空音频（调用方给提示，不静默）。
     */
    suspend fun previewVoice(sid: Int, text: String): Boolean = withContext(Dispatchers.IO) {
        val engine = tts ?: return@withContext false
        val continuous = RouteTable.continuousDialog
        interruptQuietly()
        try {
            sessionMutex.withLock {
                val pcm = try {
                    engine.synthesize(text, sid.toString())
                } catch (e: Throwable) {
                    AppLog.w(TAG, "试听合成失败 sid=$sid: code=${LogPrivacy.errorCode(e)}")
                    return@withLock false
                }
                if (pcm.isEmpty()) {
                    AppLog.w(TAG, "试听合成空音频 sid=$sid")
                    return@withLock false
                }
                val sr = sampleRateOf(engine)
                AppLog.i(TAG, "[VoicePreview] sid=$sid ${pcm.size} 采样 @${sr}Hz ${LogPrivacy.textMeta(text)}")
                player.requestFocus(context)
                player.play(pcm, sr)
                delay(pcm.size * 1000L / sr + 250L)
                player.stop()
                player.releaseFocus(context)
                setState(PetState.IDLE)
                true
            }
        } finally {
            // 试听结束=一轮收束：连续模式把监听相位接回（关=零副作用）
            if (continuous) {
                AppRouter.publish(RouterEvent.SessionEnded(AppEngines.lastDialogLanguage))
                AppLog.i(TAG, "[VoicePreview] 试听结束 → 连续对话归还监听相位")
            }
        }
    }

    private fun sampleRateOf(engine: TtsEngine): Int = engine.nativeSampleRate

    /**
     * 打断（barge-in）。
     * fromRelease=true 仅由 release() 调用（teardown 不发 SessionEnded——
     * 连续对话回听不应在引擎释放路径触发）。
     * wasBusy 门：空闲时直调 abort（防御路径）不产生回听事件。
     */
    fun abort(fromRelease: Boolean = false) {
        val wasBusy = _state.value != PetState.IDLE
        interruptQuietly()
        if (!fromRelease && wasBusy) {
            // F-16 连续对话循环：用户插话=想说话 → 打断后同样视为一轮收束
            AppRouter.publish(RouterEvent.SessionEnded(AppEngines.lastDialogLanguage))
        }
    }

    /**
     * 静默打断：停生成/停播/取消会话/停采集 + 回 IDLE，**不发布** SessionEnded。
     *
     * 调用面：abort（由调用方决定是否发布收束）、release（teardown）、
     * previewVoice（试听优先，相位由试听结束统一归还）。
     */
    private fun interruptQuietly() {
        llm?.abort()
        player.stop()
        sessionJob?.cancel()
        // 立刻停采集，不能等协程取消生效（协程可能卡在 read 里）
        mic.stop()
        setState(PetState.IDLE)
    }

    fun release() {
        routerJob?.cancel(); routerJob = null
        abort(fromRelease = true)
        asr?.close(); asr = null
        tts?.close(); tts = null
        llm?.release(); llm = null
    }

    companion object {
        private const val TAG = "ConvEngine"

        /**
         * DEF-15 噪声轮门（2026-10-27）：VAD 语音帧下限。16 帧 × 20ms = 0.32s。
         * 3 字以上正常语句≥0.4s；低于此值=底噪/咳嗽/震动，ASR 即便出字也按
         * 噪声丢弃（实测 8 帧底噪解出「不能与」并触发过一次自说）。
         */
        private const val MIN_SPEECH_FRAMES = 16

        /**
         * DEF-13b 判据件：两段文本的最长公共子串长度（OG 动态规划，
         * 短句语料 O(m·n) 在 30×百级别为 O(10⁴)，引擎线程零压力）。
         * 用于「识别文本 ↔ 上轮 assistant 台词」的重合度量——
         * 机自声回环（TTS 播放被 mic 录进下窗）的内容级拦截依据。
         */
        private fun echoLcs(a: String, b: String): Int {
            if (a.isEmpty() || b.isEmpty()) return 0
            var best = 0
            var prev = IntArray(b.length + 1)
            val cur = IntArray(b.length + 1)
            for (i in 1..a.length) {
                for (j in 1..b.length) {
                    cur[j] = if (a[i - 1] == b[j - 1]) prev[j - 1] + 1 else 0
                    if (cur[j] > best) best = cur[j]
                }
                System.arraycopy(cur, 0, prev, 0, cur.size)
                java.util.Arrays.fill(cur, 0)
            }
            return best
        }
    }
}