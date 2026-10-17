package com.naoacrtoc.app.pet

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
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
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.naoacrtoc.app.MainActivity
import com.naoacrtoc.app.R
import com.naoacrtoc.core.pipeline.PetState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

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
    private var bubbleView: View? = null

    /** 状态由 Service 持有，悬浮窗只是渲染器（F-01） */
    private val _state = MutableStateFlow(PetState.IDLE)
    val state: StateFlow<PetState> = _state.asStateFlow()

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)

        // 步骤 1~2：先有可见悬浮窗
        ensurePetWindow()

        // 步骤 3：前台化
        startForegroundCompat()

        return START_STICKY
    }

    /**
     * 确保悬浮窗存在且可见。
     * @return true 表示窗口当前可见
     */
    private fun ensurePetWindow(): Boolean {
        val wm = windowManager ?: return false
        if (petView != null) {
            val v = petView!!.windowVisibility == View.VISIBLE
            if (!v) removePetWindow()
            else return true
        }

        val view = TextView(this).apply {
            text = getString(R.string.pet_idle)
            setBackgroundResource(R.drawable.pet_bubble_bg)
            setPadding(24, 16, 24, 16)
        }
        try {
            wm.addView(view, PetWindowParams.idle(this))
            petView = view
            Log.i(TAG, "悬浮窗已添加 visibility=${view.windowVisibility}")
            return true
        } catch (e: Exception) {
            // 未授予 SYSTEM_ALERT_WINDOW 时会走到这里
            Log.e(TAG, "悬浮窗添加失败（缺少 SYSTEM_ALERT_WINDOW？）", e)
            return false
        }
    }

    private fun removePetWindow() {
        val wm = windowManager ?: return
        petView?.let { runCatching { wm.removeView(it) } }
        petView = null
    }

    private fun startForegroundCompat() {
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

    /** 状态迁移由管道调用，Service 只做转发与渲染 */
    fun onPipelineState(next: PetState) {
        _state.value = next
        petView?.let { v ->
            if (v is TextView) v.text = getString(stateLabel(next))
        }
    }

    private fun stateLabel(s: PetState): Int = when (s) {
        PetState.IDLE -> R.string.pet_idle
        PetState.LISTENING -> R.string.pet_listening
        PetState.THINKING -> R.string.pet_thinking
        PetState.SPEAKING -> R.string.pet_speaking
        PetState.ERROR -> R.string.pet_error
    }

    override fun onDestroy() {
        removePetWindow()
        super.onDestroy()
    }

    override fun onBind(intent: Intent): IBinder? {
        super.onBind(intent)
        return null
    }

    companion object {
        private const val TAG = "PetService"
        private const val CHANNEL_ID = "pet_channel"
        private const val NOTIF_ID = 1001
    }
}