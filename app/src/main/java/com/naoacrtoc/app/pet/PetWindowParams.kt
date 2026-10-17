package com.naoacrtoc.app.pet

import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView

/**
 * 悬浮窗参数工厂。
 *
 * 关键约束（ADR-001 / F-01）：
 *  - 默认 `FLAG_NOT_TOUCHABLE`，不阻塞用户在其他应用的操作
 *  - 展开交互气泡时才使用可触摸窗口
 */
object PetWindowParams {

    /** 常驻宠物窗：不可触摸，点击穿透 */
    fun idle(context: android.content.Context): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            android.graphics.PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 24
            y = 240
        }

    /** 交互气泡：可触摸、可获取焦点 */
    fun bubble(context: android.content.Context): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            android.graphics.PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.BOTTOM
        }
}