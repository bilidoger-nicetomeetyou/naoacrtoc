package com.naoacrtoc.app.pet

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import com.naoacrtoc.core.util.AppLog

/**
 * 长按桌宠弹出的系统悬浮窗（TYPE_APPLICATION_OVERLAY）——壳层。
 *
 * 内容 = [PetPages]（浏览器式标签页，与主界面共用同一组件）；
 * 本类只管窗口生命周期（addView / removeView / toggle）。
 *
 * 历史决策（实现在这里的有意取舍）：
 *  - classic Views 而非 Compose：overlay window 挂 WindowManager 不需要
 *    LifecycleOwner/SavedState 桥接（ComposeView 在 overlay 里有一整套坑）；
 *  - 无新依赖（不引入 material/tablayout）；
 *  - focusable：EditText 需要输入法；无障碍/uiautomator 可枚举（自动化验证）；
 *  - 会话异步回填历史 → PetPages 内置 2s 自刷新（开窗瞬间即就绪）。
 */
object PetTextWindow {

    private const val TAG = "PetTextWindow"

    private var view: LinearLayout? = null
    private var wm: WindowManager? = null
    private var pages: PetPages? = null

    /** 备用入口：外部指定引擎（默认走 PetService.sharedEngine） */
    fun init(context: Context, engine: () -> com.naoacrtoc.app.conversation.ConversationEngine?) {
        // 语义：悬浮窗引擎引用 == PetService.sharedEngine（PetPages 默认）。
        // 参数签名保留以防未来多引擎；当前为 no-op。
    }

    fun isShowing(): Boolean = view != null

    fun toggle(context: Context) {
        if (view != null) hide() else show(context)
    }

    @SuppressLint("InflateParams")
    fun show(context: Context) {
        if (view != null) return
        val w = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        wm = w

        val pp = PetPages(context.applicationContext)
        pages = pp

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.argb(242, 24, 26, 32))
            setPadding(dip(context, 8), dip(context, 6), dip(context, 8), dip(context, 8))
            addView(pp.build())
            addView(Button(context).apply {
                text = "关闭窗口"
                setOnClickListener { hide() }
            })
        }

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            0, // focusable：EditText 需要输入法；无障碍/uiautomator 可枚举（自动化验证）
            android.graphics.PixelFormat.TRANSLUCENT,
        )
        lp.gravity = Gravity.CENTER
        w.addView(root, lp)
        view = root
        AppLog.i(TAG, "主窗口已打开（共用 PetPages）")
    }

    fun hide() {
        pages?.dispose()
        pages = null
        try {
            view?.let { v -> wm?.removeView(v) }
        } catch (e: Exception) {
            AppLog.e(TAG, "窗口移除失败: ${e.message}")
        }
        view = null
        AppLog.i(TAG, "主窗口已关闭")
    }

    private fun dip(context: Context, v: Int): Int = (v * context.resources.displayMetrics.density).toInt()
}
