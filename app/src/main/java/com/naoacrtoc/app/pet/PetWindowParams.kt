package com.naoacrtoc.app.pet

import android.content.Context
import android.graphics.PixelFormat
import android.util.TypedValue
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView

/**
 * 悬浮窗参数工厂（ADR-001 / F-01）。
 *
 * ## 实测缺陷修正（用户反馈「悬浮图标太小，点几下就锁屏」）
 *
 * 原实现的常驻窗口是：
 *   - `FLAG_NOT_TOUCHABLE` —— 点击**直接穿透**到下层应用，宠物收不到任何点击
 *   - `WRAP_CONTENT` 的小文字气泡 —— 视觉上只有几十 dp，几乎点不准
 *
 * 两者叠加的实际后果：用户点它 → 毫无反应 → 反复点 → 屏幕超时熄灭并锁屏，
 * 表现为「黑屏卡住」。**不是崩溃，是界面根本不可交互。**
 *
 * 修正：宠物窗本身即可触摸并响应点击，同时保持**不抢焦点**
 * （`FLAG_NOT_FOCUSABLE` 保留，否则会吞掉 IME 输入和返回键）。
 */
object PetWindowParams {

    /** 宠物窗尺寸：120dp 见方，足够点中（最小可及目标 48dp，留足余量） */
    private val PET_SIZE_DP = 120

    /**
     * 常驻宠物窗：**可点击但不抢焦点**。
     *
     * 去掉 `FLAG_NOT_TOUCHABLE`（否则点击穿透，等于没有交互）
     * 去掉 `FLAG_LAYOUT_NO_LIMITS`（会让窗口被画到屏幕外/状态栏区域，
     *   是「点击到了别处」的另一个来源）
     */
    fun pet(context: Context): WindowManager.LayoutParams {
        val size = dp(context, PET_SIZE_DP)
        return WindowManager.LayoutParams(
            size,
            size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            // 可接收触摸，但不获取输入焦点（不弹键盘、不吞返回键）
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            // 避开状态栏（否则点到的可能是状态栏/通知下拉把手）
            x = dp(context, 12)
            y = dp(context, 96)
        }
    }

    /**
     * 交互气泡：可触摸、可获取焦点。
     *
     * 仅在展开交互时短暂使用；带 `FLAG_NOT_TOUCH_MODAL`，
     * 否则它会挡住整个屏幕、让用户无法点击别处。
     */
    fun bubble(context: Context): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.BOTTOM
        }

    private fun dp(context: Context, dp: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        dp.toFloat(),
        context.resources.displayMetrics,
    ).toInt()
}