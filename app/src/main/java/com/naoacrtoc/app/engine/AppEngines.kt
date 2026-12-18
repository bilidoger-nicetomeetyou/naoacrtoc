package com.naoacrtoc.app.engine

import android.content.Context
import android.util.Log
import com.naoacrtoc.app.conversation.ChatAudioStore
import com.naoacrtoc.app.conversation.ChatEntry
import com.naoacrtoc.app.conversation.ConversationEngine
import com.naoacrtoc.app.speech.ModelInstaller
import com.naoacrtoc.core.pipeline.PetState
import com.naoacrtoc.core.pipeline.Turn
import com.naoacrtoc.core.util.LogPrivacy
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 进程级引擎宿主（用户拍板：**内置模型与语音引擎随应用启动预载**，
 * 不再挂在 PetService 生命周期上）。
 *
 * 预载逻辑整体自 PetService.startPreloading()/ensureConversationReady() 迁入，
 * 语义不变：
 *  - 解压模型（~10s）→ 三引擎加载（~16s）→ LLM 前缀预热（ADR-012/F-13）；
 *  - 幂等：preloadJob 判空 + initMutex 锁内「检查→加载→赋值」
 *    （防并发双引擎——PetService 时代实测一次点击拉起 3 个引擎的缺陷）；
 *  - 失败降级为「点击时再试」，不崩。
 *
 * 与旧设计的差异（有意为之）：
 *  - PetService 停止/重启**不释放**引擎——桌宠关掉，聊天页照常对话/回放；
 *  - 引擎生命周期 = 进程生命周期（无显式 close；释放随进程死亡回收）；
 *  - 状态统一出口 [pipeline]：预载期 LOADING → 就绪 IDLE → 运行态
 *    （LISTENING/THINKING/SPEAKING），PetService 订阅之驱动桌宠表现。
 */
object AppEngines {
    private const val TAG = "AppEngines"

    /** 引擎运行作用域：独立于任何 Service/Activity 生命周期（仅进程死亡才终止） */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 引擎初始化互斥：同一时刻只构建一个 ConversationEngine */
    private val initMutex = Mutex()

    /** 预热只做一次（startPreload 内完成，并发调用方无感） */
    private val warmupDone = AtomicBoolean(false)

    private var preloadJob: Job? = null
    private var persistJob: Job? = null

    @Volatile
    private var engine: ConversationEngine? = null

    /** 兼承服务侧原 onPipelineState 通道 */
    private val _pipeline = MutableStateFlow(PetState.LOADING)
    val pipeline: StateFlow<PetState> = _pipeline.asStateFlow()

    /**
     * r7 跨入口共享「上一轮对话语言」回退态（D-QTTS-r7 §2 裁决二-3）：
     *  - **内存级，不落 Prefs**（持久化需另报裁决）；
     *  - 仅生产会话 `onDone(true)` 后由 [ConversationEngine] 更新；
     *    catch/onDone(false) 路径不更新；`ephemeral=true` 探针会话不更新
     *    （防探针语料污染生产回退态——验收断言之一）；
     *  - 桌宠与聊天页共用同一份；默认 "en"。
     */
    @Volatile
    var lastDialogLanguage: String = "en"

    /** 引擎句柄（null=尚未建好或初始化失败）。服务/聊天页共用 */
    fun engine(): ConversationEngine? = engine

    /** 预载进行中？（pet_ still_loading 提示、等待路径用） */
    fun preloadActive(): Boolean = preloadJob?.isActive == true

    /**
     * 应用启动（MainActivity / PetService 任一先到者）触发。幂等。
     * @param appContext 调用方 applicationContext（只用于模型解压与引擎资产路径）
     */
    fun startPreload(appContext: Context) {
        if (preloadJob?.isActive == true) return
        if (engine != null) return

        preloadJob = scope.launch {
            val t0 = System.currentTimeMillis()
            _pipeline.value = PetState.LOADING

            // D-ROUTE-02：路由中枢接线总装点——core 路由面零 android 依赖，
            // AppLog 由 app 侧首装点注入（一条 log 走既统一出口）
            com.naoacrtoc.app.speech.AppRouteRegistry.installLogSink()

            // 1) 安装模型：内置资产解压或下载模式校验（ADR-013 / ADR-022）
            if (!ModelInstaller.installIfNeeded(appContext)) {
                val missing = ModelInstaller.verify(appContext)
                Log.i(TAG, "模型尚未就绪，跳过预载（缺失 ${missing.size} 项）")
                _pipeline.value = PetState.IDLE
                return@launch
            }

            // 2) 加载三个引擎（约 16 秒）→ 就绪后回填磁盘历史（进程重启不丢聊天记录）
            val ok = ensureReady(appContext)
            if (!ok) {
                Log.e(TAG, "预加载失败，将在用户点击时重试")
                _pipeline.value = PetState.IDLE
                return@launch
            }

            // 3) 预热 LLM 前缀缓存（ADR-012 / F-13-3）：不预热首轮
            //    prefill 2624ms、首音频 5.3s；预热后 520ms / 200ms 级
            if (warmupDone.compareAndSet(false, true)) {
                runCatching { engine?.warmUp() }
                    .onFailure { Log.w(TAG, "预热失败: code=${LogPrivacy.errorCode(it)}") }
            }

            Log.i(TAG, "预加载完成，耗时 ${System.currentTimeMillis() - t0}ms")
            _pipeline.value = PetState.IDLE

            // 4) 记录守护写：5s 全量落盘 + 各轮 onAnswer 即时写（崩溃/进程回收最多丢当轮）
            persistJob = scope.launch {
                while (true) {
                    delay(5000)
                    persist(appContext)
                }
            }
        }
    }

    // ================= 聊天记录持久化（进程级，非 app files 外发） =================

    private const val HISTORY_FILE = "chat_history.json"

    /**
     * 幂等初始化引擎（点击兜底/预载共用）。
     * 必须锁内「检查 → 加载 → 赋值」，否则并发调用各建一个引擎
     * （原注释缺陷记录：一次点击 3 引擎 × ~1GB 内存，争用原生资源）。
     */
    private suspend fun ensureReady(appContext: Context): Boolean =
        initMutex.withLock {
            engine?.let { return@withLock true }
            val e = ConversationEngine(
                context = appContext,
                scope = scope,
                onState = { st -> _pipeline.value = st },
                onHeard = { text ->
                    Log.i(TAG, "听到: ${LogPrivacy.textMeta(text)}")
                    persist(appContext)
                },
                onAnswer = { text ->
                    Log.i(TAG, "回答: ${LogPrivacy.textMeta(text)}")
                    persist(appContext) // 每轮末即时落盘（崩溃只丢未说完的当轮）
                },
            )
            if (!e.init()) return@withLock false
            // D-ROUTE-03：路由控制面 attach（生产唯一通道——UI/桌宠 publish
            // 请求事件、引擎独占订阅；engine 注册前订阅先在，无请求丢失窗口）
            e.subscribeRouter(scope)
            val saved = loadHistory(appContext)
            if (saved.isNotEmpty()) {
                e.restoreHistory(saved)
                Log.i(TAG, "历史回填 ${saved.size} 条（进程重启不丢记录）")
            }
            engine = e
            true
        }

    /**
     * 音色试听（DEF-21 设置页入口）：确保引擎就绪后用现役 TTS 合成并播放。
     * 未就绪（模型缺失/加载失败）返回 false——由 UI 给显式提示，不静默。
     */
    suspend fun previewVoice(appContext: Context, sid: Int, text: String): Boolean {
        if (!ensureReady(appContext)) return false
        return engine?.previewVoice(sid, text) ?: false
    }

    /**
     * 清空聊天记录（宿主+磁盘）。设置页入口调用。
     */
    fun clearHistory(appContext: Context) {
        engine?.restoreHistory(emptyList())
        runCatching { File(appContext.filesDir, HISTORY_FILE).delete() }
        // DEF-8④：音频持久化目录同清（prune 传空保留集 = 全目录清空）
        runCatching { com.naoacrtoc.app.conversation.ChatAudioStore(appContext).prune(emptySet()) }
        Log.i(TAG, "聊天记录已清空")
    }

    private fun persist(appContext: Context) {
        val snap = engine?.chatSnapshot().orEmpty()
        runCatching {
            val arr = org.json.JSONArray()
            val keepAudio = HashSet<String>()
            snap.forEach { e ->
                val o = org.json.JSONObject()
                    .put("r", e.role.name)
                    .put("t", e.text)
                    .put("ts", e.ts)
                // DEF-8④：持久化 WAV 键（audioFace 本体不进 JSON——50 条 ×±320KB）
                if (e.audioFile != null) {
                    o.put("af", e.audioFile)
                    keepAudio.add(e.audioFile)
                }
                arr.put(o)
            }
            val f = File(appContext.filesDir, HISTORY_FILE)
            val tmp = File(appContext.filesDir, "$HISTORY_FILE.tmp")
            tmp.writeText(arr.toString())
            f.delete()
            if (!tmp.renameTo(f)) tmp.delete()
            // DEF-8④ 孤儿清扫：chatLog 50 上限淘汰面在 WAV 目录留下的残留
            ChatAudioStore(appContext).prune(keepAudio)
        }.onFailure { Log.w(TAG, "记录落盘失败: code=${LogPrivacy.errorCode(it)}") }
    }

    private fun loadHistory(appContext: Context): List<ChatEntry> = runCatching {
        val f = File(appContext.filesDir, HISTORY_FILE)
        if (!f.exists()) return@runCatching emptyList()
        val a = org.json.JSONArray(f.readText())
        (0 until a.length()).map { i ->
            val o = a.getJSONObject(i)
            // DEF-8④：audio 一律 null + audioFile 键恢复——▶ 可见、点击 lazy
            // 解码（常驻内存不变；部分旧文件被清→回放时缺源面在 replay 引擎有日志）
            ChatEntry(
                role = Turn.Role.valueOf(o.getString("r")),
                text = o.getString("t"),
                audio = null,
                sr = 0,
                ts = o.optLong("ts", 0L),
                audioFile = o.optString("af", "").takeIf { it.isNotEmpty() },
            )
        }
    }.getOrDefault(emptyList())
}
