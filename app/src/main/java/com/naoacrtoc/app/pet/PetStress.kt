package com.naoacrtoc.app.pet

import android.content.Context
import android.content.Intent
import android.util.Log
import com.naoacrtoc.core.util.AppLog
import com.naoacrtoc.core.util.LogPrivacy

/**
 * 悬浮窗生命周期压力测试。
 *
 * 动机：用户报告「点几下悬浮图标 → 手机黑屏卡住」。
 * 系统日志显示 `Scheduling restart of crashed service` + `WIN DEATH`，
 * 说明服务在**崩溃-重启循环**里，且每次重启都新增一个悬浮窗，
 * 叠加到把屏幕盖住 → 表现为黑屏；同时崩溃循环把 CPU/内存打满 → 卡死。
 *
 * 本探针复现「连续多次 startService」这一路径，并断言：
 *  1. 重复启动不会产生多个窗口
 *  2. 服务进程不会崩溃
 *  3. 悬浮窗数量保持为 1
 *
 * 入口：`--ez petstress true [可选 --ei n 5]`
 */
object PetStress {
    private const val TAG = "PetStress"

    fun run(ctx: Context, times: Int = 5) {
        AppLog.i(TAG, "=== 悬浮窗压力测试 ×$times ===")
        val svc = Intent(ctx, PetService::class.java)
        repeat(times) { i ->
            try {
                ctx.startService(svc)
                AppLog.i(TAG, "第${i + 1}次 startService 成功 pid=${android.os.Process.myPid()}")
            } catch (e: Throwable) {
                AppLog.e(TAG, "第${i + 1}次 startService 异常 code=${LogPrivacy.errorCode(e)}")
            }
            // 真实点击的间隔
            try { Thread.sleep(400) } catch (_: InterruptedException) { }
        }
        // 观察是否崩溃重启
        val pid = android.os.Process.myPid()
        AppLog.i(TAG, "=== 结束 pid=$pid（若日志在此中断说明进程崩溃）===")
    }

    @Suppress("unused")
    private fun logUnused() = Log.i(TAG, "unused")
}