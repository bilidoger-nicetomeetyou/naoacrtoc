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
import com.naoacrtoc.app.conversation.ChatEntry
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
    private var overlayPermText: TextView? = null
    private var micPermText: TextView? = null
    private var chatListWrap: LinearLayout? = null
    private var chatScroll: ScrollView? = null
    private var chatInput: EditText? = null
    private var chatSig: String? = null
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
                refreshPerm()
                modelLabel?.text = "当前模型：${currentModelLabel()}"
                h.postDelayed(this, 2000)
            }
        }
        tickJob = job
        h.postDelayed(job, 2000)
    }

    /** tab 切换（浏览器语义）：高亮当前 cell，内容区只显示对应页（公开：主界面/服务可切） */
    fun selectPage(idx: Int) {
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

        // R-UI-4：权限检测移到设置标签页（原主界面 Compose 卡片已删）
        col.addView(sectionTitle(c, "── 设置 · 权限状态 ──"))
        val overlayT = TextView(c).apply { setTextColor(Color.LTGRAY); textSize = 12f }
        overlayPermText = overlayT
        col.addView(overlayT)
        col.addView(Button(c).apply {
            text = "悬浮窗权限 · 去系统设置授权"
            setOnClickListener {
                runCatching {
                    c.startActivity(
                        Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:${c.packageName}"),
                        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                }.onFailure { toast(c, "打开系统设置失败：${it.message}") }
            }
        })
        val micT = TextView(c).apply { setTextColor(Color.LTGRAY); textSize = 12f }
        micPermText = micT
        col.addView(micT)
        col.addView(Button(c).apply {
            text = "麦克风权限 · 授予"
            setOnClickListener {
                val act = activity
                if (act == null) toast(c, "需在主界面里点击（Activity 上下文）")
                else androidx.core.app.ActivityCompat.requestPermissions(
                    act, arrayOf(android.Manifest.permission.RECORD_AUDIO), 4103,
                )
            }
        })
        refreshPerm()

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
            // 用户拍板（R-UI-5）：删除「授权后自动列出 Download/Models…」按钮，
            // 只保留零授权主路径（浏览文件选择模型）+ 授权后的机会性列表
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

    // ================= 对话页（R-UI-6/7/8：微信式气泡聊天） =================

    private fun buildChatPage(c: Context): LinearLayout {
        val col = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }

        val scroll = ScrollView(c)
        val wrap = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dip(c, 4), 0, dip(c, 4))
        }
        scroll.addView(wrap)
        chatScroll = scroll
        chatListWrap = wrap
        col.addView(scroll, LinearLayout.LayoutParams(MATCH, dip(c, 300)))

        // 输入行：文字（EditText+发送）/ 语音（复用引擎点击说话链路，VAD 自动判说完）
        val row = LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dip(c, 6), 0, 0)
        }
        val input = EditText(c).apply {
            setHint("输入消息…")
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
            setSingleLine(true)
        }
        chatInput = input
        row.addView(
            input,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        row.addView(
            Button(c).apply {
                text = "语音"
                setOnClickListener { voiceChat() }
            },
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        row.addView(
            Button(c).apply {
                text = "发送"
                setOnClickListener { sendChat() }
            },
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        col.addView(row)

        col.addView(Button(c).apply {
            text = "保存文本到 Documents/naoacrtoc"
            setOnClickListener { saveHistory() }
        })
        refreshChat()
        return col
    }

    private fun sendChat() {
        val t = chatInput?.text?.toString()?.trim().orEmpty()
        if (t.isEmpty()) return
        val ok = engineRef()?.sayText(t) == true
        if (ok) {
            chatInput?.setText("")
            refreshChat()
        } else {
            toast(context, "宠物正忙（录音/思考/说话中），稍后再发")
        }
    }

    private fun voiceChat() {
        val e = engineRef()
        if (e == null) {
            toast(context, "引擎尚未就绪（等待桌宠预载）")
            return
        }
        if (e.isBusy()) {
            toast(context, "宠物正忙，稍后再说")
            return
        }
        e.startListening()
        toast(context, "说吧 —— 停顿后自动发送")
        refreshChat()
    }

    private fun bubbleRow(e: ChatEntry, idx: Int): View {
        val c = context
        val user = e.role == com.naoacrtoc.core.pipeline.Turn.Role.USER
        val row = LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = if (user) Gravity.END else Gravity.START
        }
        val bubble = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(if (user) Color.rgb(149, 236, 105) else Color.rgb(58, 63, 75))
                cornerRadius = dip(c, 14).toFloat()
            }
            setPadding(dip(c, 10), dip(c, 6), dip(c, 10), dip(c, 6))
        }
        bubble.addView(
            TextView(c).apply {
                text = e.text.trim()
                setTextColor(if (user) Color.BLACK else Color.WHITE)
                textSize = 13f
            },
        )
        e.audio?.let {
            bubble.addView(
                TextView(c).apply {
                    text = "▶ 语音 ${"%.1f".format(it.size / e.sr.toFloat())}s"
                    setTextColor(if (user) Color.rgb(0, 90, 0) else Color.rgb(140, 190, 255))
                    textSize = 12f
                    setPadding(0, dip(c, 4), 0, 0)
                    setOnClickListener {
                        if (engineRef()?.replayChatAudio(idx) != true) {
                            toast(c, "正忙，稍后再放")
                        }
                    }
                },
            )
        }
        row.addView(
            bubble,
            LinearLayout.LayoutParams(dip(c, 110), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                setMargins(0, dip(c, 4), 0, dip(c, 4))
            },
        )
        return row
    }

    private fun refreshChat() {
        val list = engineRef()?.chatSnapshot().orEmpty()
        val sig = list.joinToString("|") { "${it.role},${it.text.hashCode()},${it.audio != null}" } +
            "#${list.size}"
        if (sig == chatSig) return
        chatSig = sig
        val wrap = chatListWrap ?: return
        wrap.removeAllViews()
        if (list.isEmpty()) {
            wrap.addView(TextView(context).apply {
                text = "（还没有对话。输入/语音，或点桌宠说话，这里同步语音与文字）"
                setTextColor(Color.GRAY); textSize = 12f
                setPadding(0, dip(context, 8), 0, 0)
            })
        } else {
            list.forEachIndexed { i, e -> wrap.addView(bubbleRow(e, i)) }
        }
        chatScroll?.post { chatScroll?.fullScroll(View.FOCUS_DOWN) }
    }

    private fun refreshPerm() {
        val ov = Settings.canDrawOverlays(context)
        overlayPermText?.text = "悬浮窗权限：${if (ov) "已授予" else "未授予"}"
        val mic = androidx.core.content.ContextCompat.checkSelfPermission(
            context, android.Manifest.permission.RECORD_AUDIO,
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        micPermText?.text = "麦克风权限：${if (mic) "已授予" else "未授予"}"
    }

    private fun saveHistory() {
        // 保存聊天页全量（50 条，比 LLM context 的 8 轮全，R-UI-7）
        val h = engineRef()?.chatSnapshot().orEmpty()
        if (h.isEmpty()) {
            toast(context, "暂无历史可保存")
            return
        }
        val name = "chat_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".txt"
        runCatching { ChatArchive.saveText(context, name, ChatArchive.render(h.map {
            com.naoacrtoc.core.pipeline.Turn(it.role, it.text)
        })) }
            .onSuccess { toast(context, "已保存：$it") }
            .onFailure {
                AppLog.e("PetPages", "保存失败: $it")
                toast(context, "保存失败：${it.message}")
            }
    }

    // ================= 小件 =================

    fun refreshAll() {
        refreshPerm()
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
