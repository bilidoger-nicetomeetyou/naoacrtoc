package com.naoacrtoc.app

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.naoacrtoc.app.pet.PetService
import com.naoacrtoc.app.speech.ModelInstaller
import com.naoacrtoc.app.ui.main.MainScreen
import com.naoacrtoc.app.ui.main.MicPermission
import com.naoacrtoc.app.ui.theme.NaoacrtocTheme
import com.naoacrtoc.core.util.LogPrivacy

class MainActivity : ComponentActivity() {

    private var hasOverlay by mutableStateOf(false)
    private var hasMic by mutableStateOf(false)

    private val micLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            hasMic = granted
            // 授权成功 → 继续原本「启动即开宠物 + 转后台」的启动链
            // （pm clear 会撤销 RECORD_AUDIO，这时自动启动链会在权限这里断掉）
            if (granted && Settings.canDrawOverlays(this) && !PetService.isRunning.value) {
                autoStartPet()
            }
        }

    /** SAF 文件浏览已迁入设置页签（ui/main/SettingsPage 的 OpenDocument launcher，ADR-015 零授权主线） */

    override fun onResume() {
        super.onResume()
        // 主界面前台：收起宠物浮层（聊天页/按钮可点；服务未运行时 no-op）
        com.naoacrtoc.app.pet.PetService.setPetBubbleHidden(true)
        Log.i("MainActivity", "onResume serviceRunning=${PetService.isRunning.value}")
        // 服务已在跑 → 主界面不该再自动最小化（用户显式回主界面 = 想交互）
        // 从「悬浮窗权限」设置页返回时补启动（首次进入时还没权限）
        val overlayNow = Settings.canDrawOverlays(this)
        val micNow = checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        if (micNow && !hasMic) {
            hasMic = true
        }
        if (hasOverlay != overlayNow) hasOverlay = overlayNow
        // 权限补齐后补启动宠物（照应 pm clear / 设置页手动授权两条路径）
        if (overlayNow && micNow && !PetService.isRunning.value && !probeRun) {
            autoStartPet()
            return
        }
        // 麦克风仍缺：重新发起授权请求。
        // 实测：权限对话框无人响应 ~15s 会被系统收回，用户回到应用缩略图后
        // 不在点应用就没第二次机会了 —— 必须在 onResume 重拉。
        // 节流 5s，防止系统在授权对话框一闪而过时反复弹窗。
        if (overlayNow && !micNow && !PetService.isRunning.value) {
            ensureMicGranted()
        }
    }

    override fun onStop() {
        super.onStop()
        // 主界面退后台（HOME / finish / 切走）：恢复宠物浮层（服务未运行时 no-op）
        com.naoacrtoc.app.pet.PetService.setPetBubbleHidden(false)
    }

    /**
     * 发起麦克风授权（带 5s 节流）。
     *
     * 【实测缺陷】onCreate 与紧随的 onResume 都会走到这里，
     * 连发两次 RequestPermission 会让第二个请求顶掉第一个，
     * 对话框直接消失（权限留下未授权状态）—— 节流是必须的。
     *
     * P-C3：永久拒绝（Android 11+ 连续两次拒绝 / 勾选不再询问）后系统不再弹框，
     * 这里不再自动重拉；设置页会给出“打开应用设置”的入口。
     */
    private fun ensureMicGranted() {
        if (hasMic) return
        val state = MicPermission.current(this)
        if (!MicPermission.shouldAutoRequest(state)) return
        val now = System.currentTimeMillis()
        if (now - lastPermissionPromptMs < PERMISSION_PROMPT_THROTTLE_MS) return
        lastPermissionPromptMs = now
        MicPermission.markRequested(this)
        micLauncher.launch(Manifest.permission.RECORD_AUDIO)
    }

    private var lastPermissionPromptMs = 0L
    private val PERMISSION_PROMPT_THROTTLE_MS = 5_000L
    /** 本进程为 Debug 探针会话：探针独占引擎，onCreate/onResume 都不起 PetService（ADR-014）。 */
    private var probeRun = false

    /**
     * 自动启动桌面宠物。
     *
     * 前提是已授予 SYSTEM_ALERT_WINDOW —— 没有它 startForegroundService
     * 会失败（实测报「服务未导出」或窗口添加异常）。
     */
    private fun autoStartPet() {
        if (!Settings.canDrawOverlays(this)) {
            // 去系统设置页开悬浮窗权限
            runCatching {
                startActivity(
                    Intent(
                        android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        android.net.Uri.parse("package:$packageName"),
                    ),
                )
            }
            return
        }
        runCatching {
            startForegroundService(Intent(this, PetService::class.java))
            Log.i("MainActivity", "服务已拉起 → finish 主界面（桌宠独立存活）")
        }.onFailure {
            Log.w("AutoStart", "启动失败: code=${LogPrivacy.errorCode(it)}")
            return
        }
        // 转后台：宠物已是悬浮窗，主界面无需占据前台。
        // 用 finish 而非 moveTaskToBack（实测 OnePlus 上 task 后台再
        // start 无法恢复可见性——WindowManager 焦点且回不到 Activity；
        // finish 后任务清空，下次点图标 = 新实例，服务已在跑时不会再
        // 自最小化，主界面（tab 页）可正常交互）。
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.i("MainActivity", "onCreate intent=${intent?.action} probe=${intent?.getBooleanExtra("petloop", false)}")
        hasOverlay = Settings.canDrawOverlays(this)
        hasMic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED

        // 启动即开启桌面宠物：授予了悬浮窗权限就自动起服务，
        // 服务内部会后台预加载模型（PetService.startPreloading）。
        // 没有权限时先跳系统设置让用户开，回来后 onResume 再自动启动。
        // 【实测缺陷】pm clear（清除数据）会**同时撤销 RECORD_AUDIO 与
        // SYSTEM_ALERT_WINDOW**。只检查悬浮窗会让应用在无麦克风权限时
        // 照常启动 → 点击宠物后录音 0 秒即失败，用户看到「一直待机、
        // 点击没反应」。这里麦克风缺失时先申请，授权走 launcher 回调。
        // 探针独占（ADR-014 附随）：Debug 探针（petloop/llmbench/vadab/
        // pipelineprobe/convtest/convinject）需要**独占引擎**——探针自建引擎，
        // 若正常启动路径同时拉起 PetService（又一个引擎，2.9GB E2B 实例），
        // 双实例并发预热会互相拖慢 ≥4s（实测 G-10 firstAudio 10.2s 的伪影
        // 来源）。探针会话直接不起服务；生产点击宠物路径不受影响。
        // 注意不能用 stopService 事后补救：START_STICKY 重启 + init 中途
        // JobCancellationException（已踩坑，[ConvEngine] 初始化失败日志）。
        val probeExclusive = intent?.let {
            it.getBooleanExtra("petloop", false) ||
                it.getBooleanExtra("llmbench", false) ||
                it.getBooleanExtra("vadab", false) ||
                it.getBooleanExtra("pipelineprobe", false) ||
                it.getBooleanExtra("convtest", false) ||
                it.getBooleanExtra("convinject", false)
        } ?: false
        probeRun = probeExclusive
        // 引擎预载随**应用**启动（用户拍板）：主界面冷启即预热，桌宠服务起没起无关。
        // 探针会话豁免——探针自建隔离引擎，双实例会拖慢 G-10 且占内存。
        if (!probeExclusive) {
            com.naoacrtoc.app.engine.AppEngines.startPreload(applicationContext)
        }
        // ADR-022：模型未下载/未校验时不自动起宠物；MainScreen 会显示下载页。
        if (hasOverlay && !PetService.isRunning.value && !probeExclusive &&
            ModelInstaller.isComplete(this)
        ) {
            if (hasMic) autoStartPet()
            else ensureMicGranted()
        }


        // Debug 探针/注入意图：26 项映射表（D-QTTS-r4c）。onCreate=冷启入口；
        // 运行态 onNewIntent 走同一 dispatch（N-1 修复）。探针独占（预载豁免）
        // 语义保持在上方原位（ADR-014 附），不进映射表。
        // 门控写在调用点：沿用 r1-r3 实证的剥离形态（编译期常量分支 → 分支体不发射），
        // dispatch 内部再守一道（防绕用）。
        if (com.naoacrtoc.app.BuildConfig.DEBUG) DebugIntents.dispatch(this, intent, coldStart = true)
        enableEdgeToEdge()
        setContent {
            NaoacrtocTheme {
                MainScreen()
            }
        }
    }

    /** 运行态重发：同一映射入口（D-QTTS-r4c）。探针类重触发=修 N-1；
     *  petsay/pet_autostart 为语义 B（冷启动 only），运行态给显式跳过日志。 */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (com.naoacrtoc.app.BuildConfig.DEBUG) DebugIntents.dispatch(this, intent, coldStart = false)
    }
}