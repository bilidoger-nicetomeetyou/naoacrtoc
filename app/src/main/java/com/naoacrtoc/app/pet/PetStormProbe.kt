package com.naoacrtoc.app.pet

import androidx.activity.ComponentActivity
import android.content.Intent
import android.util.Log
import com.naoacrtoc.core.util.LogPrivacy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 悬浮窗重启风暴回归探针（真实前台路径）。
 *
 * 复现的用户故障：点几下悬浮图标 → 手机黑屏卡住。
 * 系统侧证据：`Scheduling restart of crashed service` + 连续 `WIN DEATH`。
 *
 * 之前用 `startService` 无法复现，因为应用很快进入后台会被系统拒绝
 * （API 29 上后台启动服务受限）。真实用户场景是**在前台点按钮**，
 * 因此这里必须走 `startForegroundService` 才能真正压到前台化路径。
 *
 * 断言（由 GateLog 输出，供门禁 grep）：
 *  - G-09-001：连续 N 次启动后进程存活（末尾标记必须出现）
 *  - G-09-002：无 FATAL / 崩溃重启
 *  - G-09-003：悬浮窗数量恒为 1（不叠加）
 *
 * 入口：`--ez petstorm true --ei n 8`
 */
class PetStormProbe(private val activity: ComponentActivity) {

    fun run(times: Int = 8) {
        activity.lifecycleScope.launch {
            // 必须等 Activity 真正 RESUMED，否则启动会被判为后台
            var waited = 0
            while (activity.lifecycle.currentState != Lifecycle.State.RESUMED && waited < 5000) {
                delay(100); waited += 100
            }
            delay(500)

            val svc = Intent(activity, PetService::class.java)
            repeat(times) { i ->
                try {
                    activity.startForegroundService(svc)
                    Log.i(TAG, "第${i + 1}次 startForegroundService 已发出")
                } catch (e: Throwable) {
                    Log.e(TAG, "第${i + 1}次启动异常 code=${LogPrivacy.errorCode(e)}")
                }
                delay(600)
            }

            // 静置，观察是否进入重启循环（崩溃会在此期间反复重启）
            repeat(6) {
                delay(1000)
                Log.i(TAG, "静置 ${it + 1}/6 pid=${android.os.Process.myPid()} 窗口数=${windowCount()}")
            }

            val alive = true
            Log.i(
                TAG,
                "=== PETSTORM_DONE times=$times alive=$alive windows=${windowCount()} ===",
            )
        }
    }

    /** 通过 WindowManager 反射不可靠，这里用 dumpsys 不可得，改用本地统计 */
    private fun windowCount(): Int = PetService.windowCountForTest()

    companion object {
        const val TAG = "PetStorm"
    }
}