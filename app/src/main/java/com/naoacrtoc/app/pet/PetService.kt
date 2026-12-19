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
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.naoacrtoc.app.MainActivity
import com.naoacrtoc.app.conversation.ConversationEngine
import com.naoacrtoc.app.R
import com.naoacrtoc.core.pipeline.PetState
import com.naoacrtoc.core.router.AppRouter
import com.naoacrtoc.core.router.RouteTable
import com.naoacrtoc.core.router.RouterEvent
import com.naoacrtoc.core.util.LogPrivacy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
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
    /** addView 时刻（uptime）：区分“刚添加、等待 attach”与“真的被系统摘掉”（W6f） */
    private var petViewAddedAt = 0L
    private var petRender: PetRender? = null
    private var bubbleView: View? = null

    /** 是否已前台化。防止重复 startForeground 抛异常（ADR 见 onStartCommand） */
    private var isForeground = false

    /** 当前前台服务类型（W6g）：microphone / specialUse / 0（旧系统） */
    private var foregroundType = 0

    /**
     * DEF-22：连续对话循环是否已武装（冷启动接续只做一次）。
     *
     * 为什么必须只做一次：回合间的续听走 `SessionEnded` 消费方的 1.5s 回声
     * 冷却窗（DEF-13b）；若在每次 IDLE 都补发 `RequestSessionStart`，会绕开
     * 冷却窗把桌宠自己的 TTS 余音录回来（机自声回环）。
     */
    @Volatile
    private var continuousArmed = false

    /** 主界面在前台时隐藏宠物浮层（聊天页按钮可点，避免浮层吃点击——UTF 布局实证）；退后台恢复 */
    private var bubbleHidden = false

    /** 进程级引擎宿主（AppEngines）——服务只是使用者；停服**不释放**引擎（用户拍板） */
    private val conversation: ConversationEngine?
        get() = com.naoacrtoc.app.engine.AppEngines.engine()

    /**
     * 对话用协程作用域：**独立于 LifecycleService 的 lifecycleScope**。
     *
     * 实测缺陷：lifecycleScope 绑定生命周期，进入后台（桌面）后协程会被
     * 挂起/取消，导致「点击宠物 → 什么都不发生」。前台服务的生命周期
     * 由 startForeground 保证，不应受 Activity/Service 生命周期影响。
     * 仅在 onDestroy 时显式 cancel。（引擎本体已迁 AppEngines.scope，
     * 此处只剩服务侧编排协程：等待循环/兜底启动。）
     */
    private val convScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Debug 重放通道：动态注册的 ACTION_DEBUG_REPLAY 广播接收器（onCreate 注册/销毁注销） */
    private var debugReplayReceiver: BroadcastReceiver? = null


    /** 状态由 Service 持有，悬浮窗只是渲染器（F-01） */
    private val _state = MutableStateFlow(PetState.IDLE)
    val state: StateFlow<PetState> = _state.asStateFlow()

    override fun onCreate() {
        super.onCreate()
        instance = this
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        createNotificationChannel()
        // 引擎状态 → 桌宠表现：AppEngines.pipeline（预载 LOADING/运行态/IDLE 同源）
        // 挂 onCreate 订阅一次（onStartCommand 反复到达也不重复收集）
        convScope.launch {
            com.naoacrtoc.app.engine.AppEngines.pipeline.collect { st ->
                onPipelineState(st)
                // DEF-22（用户实报「连续对话开启 桌宠应该在监听，现在显示待机中」）：
                // 冷启动接续——持久开关为开时，引擎就绪后的**第一个** IDLE 即武装
                // 回听循环（用户不必先点一下桌宠）。只做一次：回合间 IDLE 归
                // SessionEnded 消费方的 1.5s 冷却窗管，这里再发会绕开回声冷却。
                if (st == PetState.IDLE && RouteTable.continuousDialog && !continuousArmed) {
                    continuousArmed = true
                    AppRouter.publish(RouterEvent.RequestSessionStart)
                    Log.i(TAG, "[连续对话] 冷启动接续：引擎就绪 → 进入监听")
                }
            }
        }
        // F-16 连续语音对话循环（设置态经路由表分发）：会话收束事件 → 开关位
        // （RouteTable.continuousDialog，引擎装配恢复/设置页翻转双写）→ 400ms 后
        // 重发 RequestSessionStart（相位跳变经路由；关闭=零行为变化）。tap 打断走
        // 既有 RequestAbort 通道；convScope 在 onDestroy 统一 cancel。
        convScope.launch {
            AppRouter.events.collect { ev ->
                when (ev) {
                    is RouterEvent.SessionEnded -> {
                        if (RouteTable.continuousDialog) {
                            // DEF-13b（2026-10-27「确保不要把他自己说的输入到 LLM」）：
                            // 回听冷却 400ms→1500ms——原 400ms 在播放刚结束时开新窗，
                            // 扬声器余音/房间混响（~1s 级）可被新窗前段录进 → ASR 把
                            // 自己台词识别回来 → 机自声回环。1500ms 给足衰减窗；
                            // 真实抢话（用户立即接话）损失 <1.3s 感知，可接受面。
                            kotlinx.coroutines.delay(1500)
                            // DEF-22：冷却窗内用户可能已关开关——关了就不得再续听
                            // （否则「关闭开关退出」失效，桌宠会在 1.5s 后偷偷起轮）。
                            if (!RouteTable.continuousDialog) {
                                Log.i(TAG, "[连续对话] 冷却窗内已关闭 → 不再续听")
                                return@collect
                            }
                            AppRouter.publish(RouterEvent.RequestSessionStart)
                            Log.i(TAG, "[连续对话] 收束 → 自动回听（路由表设置态开启）")
                        }
                    }

                    is RouterEvent.ContinuousModeChanged -> {
                        continuousArmed = continuousArmed || ev.on
                        if (ev.on) {
                            Log.i(TAG, "[连续对话] 设置页开启 → 立即进入监听")
                            startContinuousListening()
                        } else {
                            Log.i(TAG, "[连续对话] 设置页关闭 → 退出监听循环")
                            // 在途轮（含 20s 录音窗）立即收束；SessionEnded 分支会
                            // 复查开关位=已关 → 不再续听。
                            if (_state.value != PetState.IDLE) {
                                AppRouter.publish(RouterEvent.RequestAbort)
                            }
                            // 开关位已由设置页翻转：重绘一次标签，待机态立刻回「待机中」
                            onPipelineState(_state.value)
                        }
                    }

                    else -> Unit
                }
            }
        }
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
            val replayFilter = IntentFilter(ACTION_DEBUG_REPLAY)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                // Android 14+ 要求动态注册广播显式声明导出性；此通道供
                // `adb shell am broadcast` 调试使用，必须保持 exported。
                registerReceiver(debugReplayReceiver, replayFilter, Context.RECEIVER_EXPORTED)
            } else {
                registerReceiver(debugReplayReceiver, replayFilter)
            }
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
            // —— D-ROUTE-03b：Debug 探针：复现「点击浮窗」生产通路（经控制面
            //    RequestSessionStart——录音→识别→回答→朗读全链，无需 UI 点击）——
            if (com.naoacrtoc.app.BuildConfig.DEBUG &&
                intent?.getBooleanExtra("pettap", false) == true
            ) {
                Log.i(TAG, "[Probe] pettap → 控制面 RequestSessionStart（浮窗点击复现）")
                com.naoacrtoc.core.router.AppRouter.publish(
                    com.naoacrtoc.core.router.RouterEvent.RequestSessionStart,
                )
            }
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
        // —— Debug 探针落空面：pettap 只在已前台分支复现「点击浮窗」（浮窗不在，
        //    点击语义无从谈起）；冷启动时段由 MainActivity 侧 DebugIntents
        //    承接（等待引擎→发布）。这里显式打点，防 extra 静默丢失（诊断黑洞）
        if (com.naoacrtoc.app.BuildConfig.DEBUG && intent?.getBooleanExtra("pettap", false) == true) {
            Log.w(TAG, "[Probe] pettap：服务非前台（冷启分支），由 MainActivity DebugIntents 承接——此处跳过")
        }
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

        // 步骤 4：随命名改变——引擎预载已迁 AppEngines（随**应用**启动），
        // 服务到这里通常只是晚到的幂等触发（MainActivity 已在进程内起过预热）。
        // 引擎状态（预载 LOADING/运行态/IDLE）统一从 AppEngines.pipeline 订阅
        //（collector 挂 onCreate，onStartCommand 重复不放重复订阅）。
        com.naoacrtoc.app.engine.AppEngines.startPreload(applicationContext)

        return START_NOT_STICKY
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
            if (!ensurePetWindow()) {
                // W6g：权限被撤销时不能留下“无窗口但仍前台”的僵尸服务。
                Log.w(TAG, "悬浮窗恢复失败（权限被撤销？），停止服务")
                isRunning.value = false
                stopSelf()
            }
        }
    }

    private fun ensurePetWindow(): Boolean {
        val wm = windowManager ?: return false

        // W6g：权限被撤销时 addView 在某些系统版本上仍可能成功
        // （API 37 模拟器实测 appops=ignore 时窗口照样加入），
        // 因此必须先显式检查，避免留下“看不见但占着悬浮窗”的僵尸服务。
        if (!Settings.canDrawOverlays(this)) {
            Log.w(TAG, "缺少悬浮窗权限，移除已有窗口")
            removePetWindow()
            return false
        }

        // 已挂着就直接返回，避免重复 addView
        petView?.let { existing ->
            if (existing.isAttachedToWindow) return true
            // addView 后到首次 traversal 之间 isAttachedToWindow 仍是 false。
            // 1s 内视为“挂载中”，不要拆建：旧实现此时会 remove+add，而
            // removePetWindow 又因未 attach 跳过 removeView，只清引用 →
            // 旧窗随后照常挂上，实测同一位置出现两个 APPLICATION_OVERLAY（W6f）。
            if (SystemClock.uptimeMillis() - petViewAddedAt < 1000L) return true
            // 没挂上（进程复用/窗口被系统回收）→ 丢掉引用重新建
            removePetWindow()
        }

        val view = buildPetView()
        return try {
            wm.addView(view, PetWindowParams.pet(this))
            petView = view
            petViewAddedAt = SystemClock.uptimeMillis()
            windowsCreated++
            // DEF-22（用户实报「连续对话开启 桌宠应该在监听，现在显示待机中」）：
            // 新窗口的初始文案是 `create()` 里的 pet_idle 默认值，而
            // AppEngines.pipeline 是 StateFlow（同值不重发）——主界面退后台
            // 重建浮层时若正处在监听/说话态，气泡会**一直**停在「待机中」，
            // 直到下一次状态变化。故建窗即回放当前状态（含连续模式的标签映射）。
            onPipelineState(_state.value)
            Log.i(TAG, "悬浮窗已添加（累计 $windowsCreated）")
            true
        } catch (e: Throwable) {
            // 未授予 SYSTEM_ALERT_WINDOW 时会走到这里（BadTokenException 等）
            Log.e(TAG, "悬浮窗添加失败（缺少 SYSTEM_ALERT_WINDOW？）: code=${LogPrivacy.errorCode(e)}")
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
            Toast.makeText(this, R.string.pet_service_mic_recovery, Toast.LENGTH_LONG).show()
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

        // W6g：权限恢复后把前台服务类型从 specialUse 升级回 microphone；
        // 否则进程虽在后台常驻，录音仍会被系统按 FGS 类型拒绝。
        startForegroundCompat()

        // 点击语义：**推一下说话**（push-to-talk）
        //   IDLE   → 开始一轮完整对话（录音 → 识别 → 回答 → 朗读）
        //   其它态 → 打断，回到待机（barge-in）
        //
        // 模型加载很重（GGUF 469MB，实测首帧 ~2s），绝不能放在点击的同步路径上，
        // 否则点击会卡住主线程 → ANR。这里只在首次点击时异步初始化。
        if (_state.value != PetState.IDLE) {
            // D-ROUTE-03：生产唯一通道——打断改为 publish 请求事件（引擎订阅处理）
            AppRouter.publish(RouterEvent.RequestAbort)
            onPipelineState(PetState.IDLE)
            Toast.makeText(this, R.string.pet_tapped_off, Toast.LENGTH_SHORT).show()
            return
        }

        // 正在预热：告诉用户还要等多久，而不是让他以为点击无效
        if (com.naoacrtoc.app.engine.AppEngines.preloadActive() && conversation == null) {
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
            // 引擎兜底：常规路径由 startPreload（应用/服务启动）处理；幂等
            com.naoacrtoc.app.engine.AppEngines.startPreload(applicationContext)
            convScope.launch {
                // 等预载完成（含预热，保证与 startPreloading 时代的启动时序一致）
                while (com.naoacrtoc.app.engine.AppEngines.preloadActive()) {
                    kotlinx.coroutines.delay(500)
                }
                val eng = com.naoacrtoc.app.engine.AppEngines.engine()
                if (eng == null) {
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
                // D-ROUTE-03：唯一通道 publish（eng 就绪 ⟹ 引擎订阅已在——请求不丢）
                AppRouter.publish(RouterEvent.RequestSessionStart)
            }
            return
        }
        if (existing.isBusy()) {
            AppRouter.publish(RouterEvent.RequestAbort)
        } else {
            AppRouter.publish(RouterEvent.RequestSessionStart)
        }
    }

    /**
     * 【仅 Debug】用注入文本跑一轮生产会话（真实 PetService 引擎，
     * 真实悬浮窗状态、真实播放路径），用于复现用户现场问题。
     * 依赖引擎已就绪：未就绪时直接报错返回。
     *
     * D-ROUTE-03：注入面走**生产控制面**（AppRouter.publish(RequestTextSession)）
     * 与聊天页生产通道同链——探针经唯一通道复现；eng.startWithText 直调面
     * 保留为 fallback（publish 面失败时探针自证通道故障而非引擎故障）。
     */
    private fun startDebugSay(text: String) {
        Log.i(TAG, "[Probe] 注入生产会话: ${LogPrivacy.textMeta(text)}")
        convScope.launch {
            // 预载进行中：等它完成（引擎在 AppEngines 宿主建，抢建会双引擎）
            while (com.naoacrtoc.app.engine.AppEngines.preloadActive()) {
                kotlinx.coroutines.delay(500)
            }
            val eng = com.naoacrtoc.app.engine.AppEngines.engine()
            if (eng == null) {
                Log.e(TAG, "[Probe] 注入失败：引擎未就绪")
                return@launch
            }
            // D-ROUTE-03：经控制面唯一通道注入（复现生产链面）
            com.naoacrtoc.core.router.AppRouter.publish(
                com.naoacrtoc.core.router.RouterEvent.RequestTextSession(text),
            )
        }
    }

    private fun hasMicPermission(): Boolean =
        androidx.core.content.ContextCompat.checkSelfPermission(
            this, android.Manifest.permission.RECORD_AUDIO,
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED

    /** 幂等移除：重复调用、未挂载、窗口已死都不应抛异常 */
    private fun removePetWindow() {
        val wm = windowManager ?: return
        petView?.let { v ->
            // 无条件尝试移除（W6f）：刚 addView、尚未 attach 的视图
            // isAttachedToWindow=false，旧实现据此跳过 removeView，只清引用，
            // 视图随后仍会被挂上 → 叠窗。removeView 对未挂载视图会抛
            // IllegalArgumentException，runCatching 吞掉即可。
            runCatching { wm.removeView(v) }
                .onFailure { Log.w(TAG, "移除悬浮窗失败: code=${LogPrivacy.errorCode(it)}") }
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
        val desiredType = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ->
                if (hasMicPermission()) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                } else {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                }
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && hasMicPermission() ->
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            else -> 0
        }
        if (isForeground && foregroundType == desiredType) return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && desiredType != 0) {
                startForeground(NOTIF_ID, buildNotification(), desiredType)
            } else {
                startForeground(NOTIF_ID, buildNotification())
            }
            isForeground = true
            foregroundType = desiredType
            Log.i(TAG, "已前台化（type=$desiredType）")
        } catch (e: Throwable) {
            // 常见于：API 31+ 后台启动前台服务被拒（ForegroundServiceStartNotAllowedException）、
            // 或已前台化后重复调用。降级继续，不崩溃。
            Log.e(TAG, "前台化失败，降级为普通服务：code=${LogPrivacy.errorCode(e)}")
            isForeground = false
            foregroundType = 0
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
        // DEF-22（用户实报「连续对话开启 桌宠应该在监听，现在显示待机中」）：
        // 连续模式下 IDLE 不是「待机」——回听循环已武装（回合间只是 1.5s 回声
        // 冷却窗），桌宠应显示连续对话态；关掉开关立刻回「待机中」。
        val label = if (next == PetState.IDLE && RouteTable.continuousDialog) {
            R.string.pet_continuous
        } else {
            stateLabel(next)
        }
        petRender?.showState(getString(label))
    }

    /**
     * DEF-22：开关开启时的起轮入口。
     *
     * 复用点击路径 [startConversationOrToggle]（含「引擎未就绪 → 等预载完成再
     * publish」的兜底：`AppRouter.events` 是无 replay 的 SharedFlow，引擎未订阅
     * 时直发会丢事件）。与点击的差别只有一处：忙碌时不打断（开启开关不该
     * 掐掉用户正在进行的对话）。
     */
    private fun startContinuousListening() {
        if (_state.value != PetState.IDLE) {
            Log.i(TAG, "[连续对话] 当前非待机（${_state.value}）→ 不另起一轮，等本轮收束后续听")
            return
        }
        startConversationOrToggle()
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
        // 引擎**不**在此释放：已随 AppEngines 归进程级（用户拍板：
        // 停服后聊天照常可用）。释放时机 = 进程死亡。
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