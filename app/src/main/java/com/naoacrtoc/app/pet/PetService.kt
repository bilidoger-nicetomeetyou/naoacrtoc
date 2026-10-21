package com.naoacrtoc.app.pet

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.lifecycleScope
import com.naoacrtoc.app.MainActivity
import com.naoacrtoc.app.conversation.ConversationEngine
import com.naoacrtoc.app.speech.ModelInstaller
import com.naoacrtoc.app.R
import com.naoacrtoc.core.pipeline.PetState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * 桌面宠物前台服务（ADR-001 / F-01）。
 *
 * **启动顺序不可颠倒**（Android 15+ 硬约束）：
 *   1. 添加悬浮窗
 *   2. 确认悬浮窗可见（`windowVisibility == VISIBLE`）
 *   3. 才允许 `startForegroundService`
 * 任何颠倒实现都会被系统抛 `ForegroundServiceStartNotAllowedException`。
 */
class PetService : LifecycleService() {

    private var windowManager: WindowManager? = null
    private var petView: View? = null
    private var petRender: PetRender? = null
    private var bubbleView: View? = null

    /** 是否已前台化。防止重复 startForeground 抛异常（ADR 见 onStartCommand） */
    private var isForeground = false

    /** 主界面在前台时隐藏宠物浮层（聊天页按钮可点，避免浮层吃点击——UTF 布局实证）；退后台恢复 */
    private var bubbleHidden = false

    /** 真实对话引擎（首次点击时懒初始化） */
    @Volatile
    private var conversation: ConversationEngine? = null

    /**
     * 对话用协程作用域：**独立于 LifecycleService 的 lifecycleScope**。
     *
     * 实测缺陷：lifecycleScope 绑定生命周期，进入后台（桌面）后协程会被
     * 挂起/取消，导致「点击宠物 → 什么都不发生」。前台服务的生命周期
     * 由 startForeground 保证，不应受 Activity/Service 生命周期影响。
     * 仅在 onDestroy 时显式 cancel。
     */
    private val convScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 预加载任务（幂等，避免重复加载 730MB 模型） */
    private var preloadJob: Job? = null

    /** Debug 重放通道：动态注册的 ACTION_DEBUG_REPLAY 广播接收器（onCreate 注册/销毁注销） */
    private var debugReplayReceiver: BroadcastReceiver? = null

    /** 预热只做一次（AtomicBoolean：两个调用方都可能触发预热） */
    private val warmupDone = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 引擎初始化互斥：保证同一时刻只构建一个 ConversationEngine */
    private val initMutex = kotlinx.coroutines.sync.Mutex()


    /** 状态由 Service 持有，悬浮窗只是渲染器（F-01） */
    private val _state = MutableStateFlow(PetState.IDLE)
    val state: StateFlow<PetState> = _state.asStateFlow()

    override fun onCreate() {
        super.onCreate()
        instance = this
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        createNotificationChannel()
        // Debug 重放通道（ADR 挂账清理）：动态注册 receiver，`am broadcast -a
        // com.naoacrtoc.action.REPLAY` 直达（结束 -a/-n 混用歧义）。服务存活
        // 才有会话可听——广播在服务死时是 no-op，与「启动不发送」语义一致。
        // 旧的 onStartCommand 分支保留（-n startservice 触发仍有效）。
        if (com.naoacrtoc.app.BuildConfig.DEBUG) {
            debugReplayReceiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context, i: Intent?) {
                    if (i?.action != ACTION_DEBUG_REPLAY) return
                    val pending = goAsync()
                    convScope.launch {
                        try {
                            com.naoacrtoc.app.speech.VadProbe.replayWav(applicationContext, "inject/loopback.wav")
                        } finally {
                            pending.finish()
                        }
                    }
                }
            }
            registerReceiver(debugReplayReceiver, IntentFilter(ACTION_DEBUG_REPLAY))
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)

        // 崩溃-重启循环的根源就在这里（实测「点几下 → 黑屏卡死」）：
        //
        //   startForegroundCompat() 在某些情况下会抛异常（API 29 上
        //   缺少 FOREGROUND_SERVICE 相关前置条件、或已被前台化后再调用）。
        //   一旦抛出，进程死亡；而 onStartCommand 返回的是 START_STICKY，
        //   系统会在 1 秒后重启服务 → 再次抛 → 无限循环。
        //   每次重启都新建一个悬浮窗（WIN DEATH 后旧窗未清理），
        //   窗口叠加 + 重启风暴把 SystemUI 拖死 → 用户看到的是「黑屏卡住」。
        //
        // 修复要点（三者缺一不可）：
        //  1. 前台化只做一次，且**捕获所有异常**——绝不让异常逃出 onStartCommand。
        //  2. 重复启动直接短路返回，不重复 addView、不重复 startForeground。
        //  3. 兜底返回 START_NOT_STICKY：万一仍崩溃也不会被系统重启。

        if (isForeground) {
            // 已经前台化，只补窗口即可（用户可能又点了一次）
            ensurePetWindow()
            // —— Debug 探针：注入文本驱动的生产会话（不依赖真人说话）——
            val say = if (com.naoacrtoc.app.BuildConfig.DEBUG) intent?.getStringExtra("petsay") else null
            if (say != null) startDebugSay(say)
            // —— Debug 探针：扬声器重放 wav（声学上等价「用户开口」，走
            //    真实录音→Silero→ASR→LLM→TTS→播放全链）——
            if (com.naoacrtoc.app.BuildConfig.DEBUG &&
                intent?.action == ACTION_DEBUG_REPLAY
            ) {
                convScope.launch {
                    com.naoacrtoc.app.speech.VadProbe.replayWav(this@PetService, "inject/loopback.wav")
                }
            }
            return START_NOT_STICKY
        }

        // 步骤 1~2：先有可见悬浮窗
        if (!ensurePetWindow()) {
            // 没有悬浮权限就别占着前台不放，直接退出，避免留下僵尸前台服务
            Log.w(TAG, "悬浮窗不可用，停止服务（缺少 SYSTEM_ALERT_WINDOW？）")
            isRunning.value = false
            stopSelf()
            return START_NOT_STICKY
        }

        // 步骤 3：前台化（异常必须在这里被吞掉）
        startForegroundCompat()
        isRunning.value = true

        // 步骤 4：**启动即开始预热**，不等用户点击。
        //
        // 动机（用户反馈「启动应用马上自动加载模型」）：原先模型解压与
        // 引擎加载都挂在首次点击上，实测首次对话要等约 25 秒
        // （解压 730MB ≈ 10s + 三个引擎加载 ≈ 16s）。
        // 那段时间里用户点下去只是看着宠物没反应，体验上等同于卡死。
        //
        // 改成服务一起来就后台加载，宠物窗显示「⏳ 加载中」，
        // 加载完点击即答。加载在 convScope(IO) 上，不阻塞主线程。
        startPreloading()

        return START_NOT_STICKY
    }

    /**
     * 后台预加载：解压模型 → 加载引擎 → 预热 LLM。
     *
     * 幂等：重复调用不会重复加载（[preloadJob] 判空 + [conversation] 判空）。
     * 失败只降级为「点击时再加载」，不阻断服务运行。
     */
    private fun startPreloading() {
        if (preloadJob?.isActive == true) return
        if (conversation != null) return   // 已加载完毕

        preloadJob = convScope.launch {
            val t0 = System.currentTimeMillis()
            onPipelineState(PetState.LOADING)

            // 1) 解压模型（首启约 10 秒）
            if (!ModelInstaller.installIfNeeded(this@PetService)) {
                val missing = ModelInstaller.verify(this@PetService)
                Log.w(TAG, "模型不完整，缺失 ${missing.size} 项: ${missing.take(3)}")
            }

            // 2) 加载三个引擎（约 16 秒）
            val ok = ensureConversationReady()
            if (!ok) {
                Log.e(TAG, "预加载失败，将在用户点击时重试")
                onPipelineState(PetState.IDLE)
                return@launch
            }

            // 3) 预热 LLM 前缀缓存（ADR-012 / F-13-3）：不预热首轮
            //    prefill 2624ms、首音频 5.3s；预热后 520ms / 2001ms。
            //    内部持有 sessionMutex，与用户对话串行，不会争用 context。
            if (!warmupDone.compareAndSet(false, true)) return@launch
            runCatching { conversation?.warmUp() }
                .onFailure { Log.w(TAG, "预热失败: ${it.message}") }

            Log.i(TAG, "预加载完成，耗时 ${System.currentTimeMillis() - t0}ms")
            onPipelineState(PetState.IDLE)
        }
    }

    /**
     * 确保悬浮窗存在且可见。
     * @return true 表示窗口当前可见
     */
    /**
     * 确保悬浮窗存在且可见。
     *
     * 判据修正（实测缺陷）：原实现用 `view.windowVisibility == View.VISIBLE`
     * 判断，但刚 addView 完读到的值是 **8（View.GONE）**，不是 0（VISIBLE）。
     * 结果是每次调用都认为「窗口不可见」→ 先 remove 再 add，
     * 连续点击就反复拆建窗口（叠加窗口泄漏 + 无谓的重布局风暴）。
     *
     * 正确判据是 `isAttachedToWindow`（API 19+）：它表示视图确实挂在窗口上。
     *
     * @return true 表示窗口当前可用
     */
    /** 浮层隐藏/恢复（主界面联动；未前台化或无窗时安全 no-op） */
    private fun setBubbleHidden(hidden: Boolean) {
        if (bubbleHidden == hidden) return
        bubbleHidden = hidden
        if (hidden) {
            Log.i(TAG, "主界面前台 → 暂时收起宠物浮层（聊天页可点）")
            removePetWindow()
        } else {
            Log.i(TAG, "主界面退后台 → 恢复宠物浮层")
            runCatching { ensurePetWindow() }
        }
    }

    private fun ensurePetWindow(): Boolean {
        val wm = windowManager ?: return false

        // 已挂着就直接返回，避免重复 addView
        petView?.let { existing ->
            if (existing.isAttachedToWindow) return true
            // 没挂上（进程复用/窗口被系统回收）→ 丢掉引用重新建
            removePetWindow()
        }

        val view = buildPetView()
        return try {
            wm.addView(view, PetWindowParams.pet(this))
            petView = view
            windowsCreated++
            Log.i(TAG, "悬浮窗已添加（累计 $windowsCreated）")
            true
        } catch (e: Throwable) {
            // 未授予 SYSTEM_ALERT_WINDOW 时会走到这里（BadTokenException 等）
            Log.e(TAG, "悬浮窗添加失败（缺少 SYSTEM_ALERT_WINDOW？）: ${e.message}", e)
            runCatching { wm.removeView(view) }
            petView = null
            false
        }
    }

    /**
     * 构建宠物视图。
     *
     * 关键：**必须可点击**。原实现只显示一行文字、没有监听器，
     * 加上窗口带 FLAG_NOT_TOUCHABLE，用户点了完全没有反应 ——
     * 这才是「点几下 → 屏幕超时 → 锁屏」的真正原因。
     */
    private fun buildPetView(): View {
        // 桌宠独立化（用户拍板 3D 路线）：视觉渲染件可替换，服务只装配行为
        val render = TextBubblePetRender()
        petRender = render
        val v = render.create(this)
        v.setOnClickListener {
            Log.i(TAG, "宠物被点击")
            handlePetTap()
        }
        // 长按 → **主界面**（用户拍板：不是弹窗——主界面自带 设置/对话 标签页，
        // 由主界面（ui/main/ MainScreen，Compose M3）承接标签页。前台服务 + 可见悬浮窗属后台启动 Activity 的豁免
        // 场景（实测可用，同 handlePetTap 权限自愈路径）；服务已运行时主界面
        // 不会自最小化（isRunning 门禁），交互后用户从桌面自己收起。
        v.setOnLongClickListener {
            Log.i(TAG, "宠物被长按 → 打开主界面（设置/对话 标签页）")
            runCatching {
                startActivity(
                    Intent(this@PetService, com.naoacrtoc.app.MainActivity::class.java)
                        .addFlags(
                            Intent.FLAG_ACTIVITY_NEW_TASK
                                or Intent.FLAG_ACTIVITY_SINGLE_TOP,
                        ),
                )
            }
            true
        }
        return v
    }

    /**
     * 处理点击。
     *
     * **必须自带可见反馈**，这是实测踩过的坑：
     * 最初实现是 `onPetClicked?.invoke()` 静默转发，而回调由 MainActivity
     * 在 `onDispose` 里置空。用户离开 Activity 回到桌面后再点宠物，
     * 回调为 null → 什么都不发生 → 「点击什么反应都没有」。
     * （点击其实有到达，只是没有任何可见回应。）
     *
     * 现在点击一律先给出反馈（吐司 + 气泡文案变化 + 状态迁移），
     * 再尝试转发给管道。管道没接上也要让用户看得见。
     */
    private fun handlePetTap() {
        // 权限自愈：pm clear 会撤销 RECORD_AUDIO；被撤销后点击宠物会
        // 「录音 0 秒即结束、无任何反馈」。这里显式检测并拉起
        // MainActivity 申请权限（本服务是前台服务 + 可见悬浮窗，
        // 属后台启动 Activity 的豁免场景；实测可用——见 20:54 现场日志修复）。
        if (!hasMicPermission()) {
            Log.w(TAG, "缺少录音权限，拉起权限申请")
            Toast.makeText(this, R.string.need_mic_permission, Toast.LENGTH_LONG).show()
            runCatching {
                startActivity(
                    Intent(this, com.naoacrtoc.app.MainActivity::class.java)
                        .addFlags(
                            android.content.Intent.FLAG_ACTIVITY_NEW_TASK
                                or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP,
                        ),
                )
            }
            return
        }

        // 点击语义：**推一下说话**（push-to-talk）
        //   IDLE   → 开始一轮完整对话（录音 → 识别 → 回答 → 朗读）
        //   其它态 → 打断，回到待机（barge-in）
        //
        // 模型加载很重（GGUF 469MB，实测首帧 ~2s），绝不能放在点击的同步路径上，
        // 否则点击会卡住主线程 → ANR。这里只在首次点击时异步初始化。
        if (_state.value != PetState.IDLE) {
            conversation?.abort()
            onPipelineState(PetState.IDLE)
            Toast.makeText(this, R.string.pet_tapped_off, Toast.LENGTH_SHORT).show()
            return
        }

        // 正在预热：告诉用户还要等多久，而不是让他以为点击无效
        if (preloadJob?.isActive == true && conversation == null) {
            Toast.makeText(this, R.string.pet_still_loading, Toast.LENGTH_SHORT).show()
        }

        startConversationOrToggle()
    }

    /**
     * 启动（或打断）一轮真实对话。
     *
     * 引擎初始化是重量级 IO（加载 4 个模型），必须放后台线程，
     * 且**不能**阻塞点击事件，否则主线程 ANR。
     */
    private fun startConversationOrToggle() {
        val existing = conversation
        if (existing == null) {
            Toast.makeText(this, R.string.pet_loading, Toast.LENGTH_SHORT).show()
            convScope.launch {
                // 模型通常已在 startPreloading() 里装好；这里是兜底
                // （预热失败或用户先于预热完成就点了）。
                if (!ModelInstaller.installIfNeeded(this@PetService)) {
                    val missing = ModelInstaller.verify(this@PetService)
                    Log.w(TAG, "模型不完整，缺失 ${missing.size} 项: ${missing.take(3)}")
                }
                // 首次初始化（后台线程）
                val ok = ensureConversationReady()
                if (!ok) {
                    onPipelineState(PetState.ERROR)
                    // Toast 必须在主线程：这里跑在 convScope(IO) 上，
                    // 直接调会抛 CalledFromWrongThreadException 让服务崩溃
                    // （实测：模型缺失时必崩，与模型问题叠加成「闪退」）
                    val handler = android.os.Handler(android.os.Looper.getMainLooper())
                    handler.post {
                        Toast.makeText(this@PetService, R.string.pet_error, Toast.LENGTH_LONG).show()
                    }
                    return@launch
                }
                // 预热（若预加载路径已做过则跳过）
                convScope.launch {
                    if (warmupDone.compareAndSet(false, true)) {
                        runCatching { conversation?.warmUp() }
                            .onFailure { Log.w(TAG, "预热失败: ${it.message}") }
                    }
                    conversation?.startListening()
                }
            }
            return
        }
        if (existing.isBusy()) existing.abort() else existing.startListening()
    }

    /**
     * 【仅 Debug】用注入文本跑一轮生产会话（真实 PetService 引擎，
     * 真实悬浮窗状态、真实播放路径），用于复现用户现场问题。
     * 依赖引擎已就绪：未就绪时直接报错返回。
     */
    private fun startDebugSay(text: String) {
        Log.i(TAG, "[Probe] 注入生产会话: [$text]")
        convScope.launch {
            // 预加载进行中：等它完成（ConversationEngine 由 preloadJob 建，
            // 这里抢建会导致双引擎 / 模型未解压完）
            while (conversation == null && preloadJob?.isActive == true) {
                kotlinx.coroutines.delay(500)
            }
            if (!ensureConversationReady()) {
                Log.e(TAG, "[Probe] 注入失败：引擎未就绪")
                return@launch
            }
            if (warmupDone.compareAndSet(false, true)) {
                runCatching { conversation?.warmUp() }
                    .onFailure { Log.w(TAG, "[Probe] 预热失败: ${it.message}") }
            }
            conversation?.startWithText(text)
        }
    }

    private fun hasMicPermission(): Boolean =
        androidx.core.content.ContextCompat.checkSelfPermission(
            this, android.Manifest.permission.RECORD_AUDIO,
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED

    /** 幂等初始化对话引擎（供点击与注入路径共用） */
    private suspend fun ensureConversationReady(): Boolean =
        initMutex.withLock {
            // 必须在锁内做「检查 → 加载 → 赋值」，否则并发调用会各建一个引擎。
            //
            // 实测缺陷：原本是 `conversation?.let { return true }` 然后
            // `engine.init()`（约 19 秒）最后才赋值。期间 conversation 仍为
            // null，所有并发的点击/预加载调用都通过检查 →
            // 实测一次点击启动了 3 个引擎（3 × ~1GB 内存），
            // 彼此争用 sherpa/llama 原生资源，表现为「说话中但没声音」。
            conversation?.let { return@withLock true }
            val engine = ConversationEngine(
                context = applicationContext,
                scope = convScope,
                onState = { st -> onPipelineState(st) },
                onHeard = { text -> Log.i(TAG, "听到: [$text]") },
                onAnswer = { text -> Log.i(TAG, "回答: [$text]") },
            )
            if (!engine.init()) return@withLock false
            conversation = engine
            sharedEngine = engine
            true
        }

    /** 幂等移除：重复调用、未挂载、窗口已死都不应抛异常 */
    private fun removePetWindow() {
        val wm = windowManager ?: return
        petView?.let { v ->
            runCatching {
                if (v.isAttachedToWindow) wm.removeView(v)
            }.onFailure { Log.w(TAG, "移除悬浮窗失败: ${it.message}") }
        }
        petView = null
    }

    /**
     * 前台化。**必须吞掉所有异常**。
     *
     * 这里的异常如果逃出去会导致进程死亡，配合 START_STICKY 就是无限重启循环
     * （见 [onStartCommand] 的注释）。失败只降级为「非前台但仍运行」，
     * 宁可没有常驻通知，也不能让系统进入重启风暴。
     */
    private fun startForegroundCompat() {
        if (isForeground) return
        try {
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                0
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIF_ID, buildNotification(), type)
            } else {
                startForeground(NOTIF_ID, buildNotification())
            }
            isForeground = true
            Log.i(TAG, "已前台化")
        } catch (e: Throwable) {
            // 常见于：API 31+ 后台启动前台服务被拒（ForegroundServiceStartNotAllowedException）、
            // 或已前台化后重复调用。降级继续，不崩溃。
            Log.e(TAG, "前台化失败，降级为普通服务：${e::class.java.simpleName}: ${e.message}", e)
            isForeground = false
        }
    }

    private fun buildNotification(): Notification {
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(getString(R.string.notif_text))
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, getString(R.string.notif_channel), NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    /**
     * 状态迁移由管道调用，Service 只做转发与渲染。
     *
     * 关键：管道跑在后台线程，而 `petView.text = ...` 属于 View 操作，
     * 只能在创建该 View 的线程（主线程）执行，否则抛
     * `CalledFromWrongThreadException`（实测踩过，导致整轮对话中断）。
     */
    fun onPipelineState(next: PetState) {
        _state.value = next
        petRender?.showState(getString(stateLabel(next)))
    }

    private fun stateLabel(s: PetState): Int = when (s) {
        PetState.LOADING -> R.string.pet_loading
        PetState.IDLE -> R.string.pet_idle
        PetState.LISTENING -> R.string.pet_listening
        PetState.THINKING -> R.string.pet_thinking
        PetState.SPEAKING -> R.string.pet_speaking
        PetState.ERROR -> R.string.pet_error
    }

    override fun onDestroy() {
        isForeground = false
        instance = null
        isRunning.value = false
        convScope.cancel()
        debugReplayReceiver?.let { runCatching { unregisterReceiver(it) } }
        debugReplayReceiver = null
        conversation?.release()
        conversation = null
        removePetWindow()
        bubbleView?.let { runCatching { windowManager?.removeView(it) } }
        bubbleView = null
        super.onDestroy()
    }

    /**
     * 不支持绑定。返回 null 并**不**调用 super——
     * LifecycleService.onBind 会启动 lifecycle，绑定语义我们用不上。
     */
    override fun onBind(intent: Intent): IBinder? = null

    companion object {
        /** 主界面 tab 页 / 悬浮窗共享的对话引擎（历史读取 + 保存入口） */
        @Volatile
        var sharedEngine: com.naoacrtoc.app.conversation.ConversationEngine? = null
            private set

        /** 主界面可见性联动（PetService 实例句柄；null=服务未运行，隐藏调用为 no-op） */
        @Volatile
        private var instance: PetService? = null

        /** MainActivity.onResume/onStop 调用：隐藏/恢复宠物浮层 */
        fun setPetBubbleHidden(hidden: Boolean) {
            instance?.setBubbleHidden(hidden)
        }

        /** 供 UI 观察服务是否在运行（Compose 按钮据此禁用"开启"） */
        @Volatile
        var isRunning: kotlinx.coroutines.flow.MutableStateFlow<Boolean> =
            kotlinx.coroutines.flow.MutableStateFlow(false)
            private set

        /** 累计创建的悬浮窗数量（供回归探针断言「不叠加」用） */
        @Volatile
        var windowsCreated: Int = 0
            private set

        fun windowCountForTest(): Int = windowsCreated

        /** Debug 探针：扬声器重放 wav（cmd_replay） */
        const val ACTION_DEBUG_REPLAY = "com.naoacrtoc.action.REPLAY"

        private const val TAG = "PetService"
        private const val CHANNEL_ID = "pet_channel"
        private const val NOTIF_ID = 1001
    }
}