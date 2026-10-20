package com.naoacrtoc.app.pet

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.naoacrtoc.app.conversation.ChatArchive
import com.naoacrtoc.app.conversation.ConversationEngine
import com.naoacrtoc.app.settings.Prefs
import com.naoacrtoc.core.util.AppLog
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 浏览器式标签页内容件（主界面与悬浮窗**共用**，用户拍板「以后加功能只需加标签页」）。
 *
 * 职责：tab 栏渲染 + 页面注册表 + 切换逻辑 + 两页内容（设置/对话）+ 2s 自刷新。
 * 不负责任何窗口管理 —— 挂 WindowManager（[PetTextWindow]）还是嵌 Compose
 * [androidx.compose.ui.viewinterop.AndroidView]（MainActivity）都无所谓。
 *
 * 页面注册：在 [pages] 里加一行 `Page("标题", ::buildXxxPage)` ——
 * tab 栏宽度超屏自动横向滚动，切换与刷新逻辑零改动。
 *
 * 参数变更语义：**下一次引擎创建生效**（Prefs 在引擎构造时读取），运行中热切换
 * 会竞态（llama KV cache 与音频流不接受换血，ADR-002 线程契约），文案已明示。
 */
class PetPages(
    private val context: Context,
    /** 主界面 Activity 弱依赖：仅 API<30 运行时权限请求用（ADR-015 授权双路） */
    var activity: android.app.Activity? = null,
    /** 引擎弱引用：对话历史从 ConversationEngine 取（悬浮窗=服务引擎；主界面=sharedEngine） */
    var engineRef: () -> ConversationEngine? = { PetService.sharedEngine },
) {

    /** 页面注册表：加功能 = 加一行 */
    private data class Page(val title: String, val builder: (Context) -> LinearLayout)

    private val pages: List<Page> = listOf(
        Page("设置", ::buildSettingsPage),
        Page("对话", ::buildChatPage),
        // 未来例：Page("多语种", ::buildLangPage)
    )

    private val tabCells: MutableMap<Int, TextView> = LinkedHashMap()
    private val pagePanels: MutableMap<Int, LinearLayout> = HashMap()
    private var selectedPage = 0
    private var chatBody: TextView? = null
    private var modelListWrap: LinearLayout? = null
    private var modelLabel: TextView? = null
    private var ticker: Handler? = null
    private var tickJob: Runnable? = null

    /** 构建内容件（tab 栏 + 内容区）；调用方负责放进自己的容器 */
    fun build(): View {
        val contentHost = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        for ((idx, page) in pages.withIndex()) {
            val cell = TextView(context).apply {
                text = page.title
                gravity = Gravity.CENTER
                textSize = 14f
                setPadding(0, dip(context, 9), 0, dip(context, 9))
                setOnClickListener { selectPage(idx) }
            }
            tabCells[idx] = cell
            val panel = page.builder(this.context)
            panel.visibility = View.GONE
            contentHost.addView(panel, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            pagePanels[idx] = panel
        }

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        root.addView(
            android.widget.HorizontalScrollView(context).apply {
                addView(LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }.also { bar ->
                    for ((i, cell) in tabCells) bar.addView(
                        cell,
                        LinearLayout.LayoutParams(dip(context, 116), LinearLayout.LayoutParams.WRAP_CONTENT),
                    )
                })
            },
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
        )
        root.addView(
            ScrollView(context).apply { addView(contentHost) },
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dip(context, 500)),
        )

        selectPage(0)
        startTicker()
        return root
    }

    /** 主界面/悬浮窗各自销毁时停轮询 */
    fun dispose() {
        tickJob?.let { ticker?.removeCallbacks(it) }
        tickJob = null
        ticker = null
    }

    private fun startTicker() {
        if (ticker != null) return
        val h = Handler(Looper.getMainLooper())
        ticker = h
        val job = object : Runnable {
            override fun run() {
                refreshChat()
                modelLabel?.text = "当前模型：${currentModelLabel()}"
                h.postDelayed(this, 2000)
            }
        }
        tickJob = job
        h.postDelayed(job, 2000)
    }

    /** tab 切换（浏览器语义）：高亮当前 cell，内容区只显示对应页 */
    private fun selectPage(idx: Int) {
        selectedPage = idx
        for ((i, cell) in tabCells) {
            val sel = i == idx
            cell.setBackgroundColor(if (sel) Color.argb(72, 64, 132, 220) else Color.argb(32, 255, 255, 255))
            cell.setTextColor(if (sel) Color.WHITE else Color.GRAY)
        }
        for ((i, panel) in pagePanels) panel.visibility = if (i == idx) View.VISIBLE else View.GONE
        AppLog.i("PetPages", "切换标签页: ${pages[idx].title}")
        if (idx == 0) {
            modelLabel?.text = "当前模型：${currentModelLabel()}"
            modelListWrap?.let { fillModelList(it) }
        } else {
            refreshChat()
        }
    }

    // ================= 设置页 =================

    private fun buildSettingsPage(c: Context): LinearLayout {
        val col = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
        col.addView(sectionTitle(c, "── 设置 · 模型加载 ──"))
        val label = TextView(c).apply { setTextColor(Color.LTGRAY); textSize = 12f }
        modelLabel = label
        col.addView(label)

        col.addView(Button(c).apply {
            text = "使用内置随包模型"
            setOnClickListener {
                Prefs.setSelectedModelPath(c, null)
                refreshAll()
                toast(c, "已切回内置模型（下次会话生效）")
            }
        })

        col.addView(Button(c).apply {
            // ADR-015：主路径「文件浏览」零授权可用；此按钮只是让 Download/Models
            // 自动便捷列表可见（机会性），不强制。
            text = "授权后自动列出 Download/Models（可选，文件浏览无需授权）"
            setOnClickListener {
                if (android.os.Build.VERSION.SDK_INT >= 30) {
                    val i = Intent(
                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:${c.packageName}"),
                    )
                    runCatching { c.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                        .onFailure {
                            runCatching {
                                c.startActivity(
                                    Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            }
                        }
                } else {
                    val act = activity
                    if (act != null) {
                        androidx.core.app.ActivityCompat.requestPermissions(
                            act,
                            arrayOf(android.Manifest.permission.READ_EXTERNAL_STORAGE),
                            4100,
                        )
                    } else {
                        toast(c, "权限请求需主界面（Activity）上下文")
                    }
                }
            }
        })

        col.addView(Button(c).apply {
            // 用户拍板：手动加载要弹**系统文件浏览界面**（SAF DocumentsUI）自己挑，
            // 不只是预设目录列表；EXTRA_INITIAL_URI 直达 Download/Models。
            text = "浏览文件选择模型…（系统文件管理器）"
            setOnClickListener {
                val act = activity
                if (act == null) {
                    toast(c, "文件浏览需在主界面里点击（Activity 上下文）")
                } else {
                    val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                        putExtra(
                            android.provider.DocumentsContract.EXTRA_INITIAL_URI,
                            "content://com.android.externalstorage.documents/document/primary%3ADownload%2FModels",
                        )
                    }
                    runCatching { act.startActivityForResult(i, 4102) }
                        .onFailure { toast(c, "系统文件选择器不可用：${it.message}") }
                }
            }
        })

        col.addView(TextView(c).apply {
            text = "Download/Models 下的 GGUF："
            setTextColor(Color.LTGRAY); textSize = 12f
        })
        val wrap = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
        modelListWrap = wrap
        col.addView(
            ScrollView(c).apply { addView(wrap) },
            LinearLayout.LayoutParams(MATCH, dip(c, 88)),
        )
        col.addView(sectionTitle(c, "── 设置 · 声音引擎（VITS 参数） ──"))
        val sidEdit = EditText(c).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(Prefs.speakerId(c).toString())
            setTextColor(Color.WHITE)
        }
        col.addView(sidEdit)

        val speedEdit = numField(c, "语速（0.5-2.0）", Prefs.speed(c))
        col.addView(speedEdit)
        val nseEdit = numField(c, "noiseScale（越小越稳）", Prefs.noiseScale(c))
        col.addView(nseEdit)
        val nseWEdit = numField(c, "noiseScaleW", Prefs.noiseScaleW(c))
        col.addView(nseWEdit)

        col.addView(sectionTitle(c, "── 设置 · 模型加载参数 ──"))
        val nctxEdit = numField(c, "nCtx（上下文长度 256..8192，默认 1024）", Prefs.nCtx(c).toFloat())
        col.addView(nctxEdit)
        val thrEdit = numField(c, "线程数（1..8，默认 4）", Prefs.nThreads(c).toFloat())
        col.addView(thrEdit)

        col.addView(Button(c).apply {
            text = "保存全部参数（下次会话生效）"
            setOnClickListener {
                val sid = sidEdit.text.toString().toIntOrNull()?.coerceIn(0, 173) ?: 0
                Prefs.setSpeakerId(c, sid)
                Prefs.setSpeed(c, speedEdit.readNum(1.0f, 0.5f, 2.0f))
                Prefs.setNoiseScale(c, nseEdit.readNum(0.3f, 0.05f, 1.0f))
                Prefs.setNoiseScaleW(c, nseWEdit.readNum(0.3f, 0.05f, 1.0f))
                nctxEdit.text.toString().toIntOrNull()?.let { Prefs.setNCtx(c, it) }
                thrEdit.text.toString().toIntOrNull()?.let { Prefs.setNThreads(c, it) }
                toast(c, "已保存：sid=$sid nCtx=${Prefs.nCtx(c)} threads=${Prefs.nThreads(c)}")
            }
        })
        return col
    }

    private fun fillModelList(wrap: LinearLayout) {
        wrap.removeAllViews()
        val models = Prefs.listDownloadModels()
        if (models.isEmpty()) {
            wrap.addView(TextView(context).apply {
                text = "  （无授权或目录为空。零授权请直接点上方「浏览文件选择模型…」，"
                setTextColor(Color.GRAY); textSize = 11f
            })
            wrap.addView(TextView(context).apply {
                text = "   系统文件管理器里任意 .gguf（含 Download/Documents）都能选）"
                setTextColor(Color.GRAY); textSize = 11f
            })
            return
        }
        for (f in models) {
            wrap.addView(TextView(context).apply {
                text = "• ${f.name}（${String.format(Locale.US, "%.0f", f.length() / 1048576.0)}MB）—— 点击选用"
                setTextColor(Color.WHITE); textSize = 12f
                setPadding(0, dip(context, 4), 0, dip(context, 4))
                setOnClickListener {
                    Prefs.setSelectedModelPath(context, f.absolutePath)
                    refreshAll()
                    toast(context, "已选：${f.name}（下次会话生效）")
                }
            })
        }
    }

    private fun currentModelLabel(): String {
        val name = Prefs.modelSourceName(context)
        return if (name.isNullOrBlank()) "内置随包（LFM2.5-230M）" else name
    }

    // ================= 对话页 =================

    private fun buildChatPage(c: Context): LinearLayout {
        val col = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
        col.addView(sectionTitle(c, "── 对话 · 历史 ──"))
        val body = TextView(c).apply { setTextColor(Color.WHITE); textSize = 12f }
        chatBody = body
        col.addView(
            ScrollView(c).apply { addView(body) },
            LinearLayout.LayoutParams(MATCH, dip(c, 190)),
        )
        col.addView(Button(c).apply {
            text = "刷新历史"
            setOnClickListener { refreshChat() }
        })
        col.addView(Button(c).apply {
            text = "保存文本到 Documents/naoacrtoc"
            setOnClickListener { saveHistory() }
        })
        refreshChat()
        return col
    }

    private fun refreshChat() {
        val h = engineRef()?.historySnapshot().orEmpty()
        val text = if (h.isEmpty()) "（暂无历史；完成一次对话后点「刷新历史」）"
        else h.joinToString("\n\n") { t ->
            "${if (t.role == com.naoacrtoc.core.pipeline.Turn.Role.USER) "我" else "宠"}: ${t.text.trim()}"
        }
        chatBody?.text = text
    }

    private fun saveHistory() {
        val h = engineRef()?.historySnapshot().orEmpty()
        if (h.isEmpty()) {
            toast(context, "暂无历史可保存")
            return
        }
        val name = "chat_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".txt"
        runCatching { ChatArchive.saveText(context, name, ChatArchive.render(h)) }
            .onSuccess { toast(context, "已保存：$it") }
            .onFailure {
                AppLog.e("PetPages", "保存失败: $it")
                toast(context, "保存失败：${it.message}")
            }
    }

    // ================= 小件 =================

    fun refreshAll() {
        modelLabel?.text = "当前模型：${currentModelLabel()}"
        modelListWrap?.let { fillModelList(it) }
        refreshChat()
    }

    private fun sectionTitle(c: Context, title: String): TextView =
        TextView(c).apply {
            text = title
            setTextColor(Color.WHITE); textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dip(c, 8), 0, dip(c, 4))
        }

    private fun numField(c: Context, hint: String, value: Float): EditText =
        EditText(c).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setHint(hint)
            setText(value.toString())
            setTextColor(Color.WHITE)
        }

    private fun EditText.readNum(def: Float, min: Float, max: Float): Float =
        text.toString().toFloatOrNull()?.coerceIn(min, max) ?: def

    private fun toast(c: Context, msg: String) {
        Toast.makeText(c, msg, Toast.LENGTH_SHORT).show()
    }

    private fun dip(c: Context, v: Int): Int = (v * c.resources.displayMetrics.density).toInt()

    private val MATCH: Int get() = LinearLayout.LayoutParams.MATCH_PARENT
}
