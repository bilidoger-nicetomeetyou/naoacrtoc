package com.naoacrtoc.app

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import android.util.Log
import com.naoacrtoc.core.util.AppLog
import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.naoacrtoc.app.pet.PetService

class MainActivity : ComponentActivity() {

    private var hasOverlay by mutableStateOf(false)
    private var hasMic by mutableStateOf(false)
    /** 主界面 tab 页持有（销毁时停其 ticker） */
    private var onPageHost: com.naoacrtoc.app.pet.PetPages? = null

    private val overlayLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            hasOverlay = Settings.canDrawOverlays(this)
        }

    private val micLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            hasMic = granted
            // 授权成功 → 继续原本「启动即开宠物 + 转后台」的启动链
            // （pm clear 会撤销 RECORD_AUDIO，这时自动启动链会在权限这里断掉）
            if (granted && Settings.canDrawOverlays(this) && !PetService.isRunning.value) {
                autoStartPet()
            }
        }

    /** SAF 文件浏览回调（PetPages 设置页「浏览文件选择模型…」REQ=4102，ADR-015 零授权主路径） */
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 4102 || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        // uri: 形式持久化（takePersistableUriPermission）；装载由引擎 /proc/self/fd 直通，
        // **不做拷贝**（2.9GB 免等待）。零授权协议：授权底账由系统在选择器内完成。
        if (com.naoacrtoc.app.settings.Prefs.setSelectedModelFromUri(this, uri)) {
            onPageHost?.refreshAll()
            Log.i("MainActivity", "模型自选（文件浏览）→ $uri")
            android.widget.Toast.makeText(this, "已选（下次会话生效）", android.widget.Toast.LENGTH_SHORT).show()
        } else {
            android.widget.Toast.makeText(this, "文件授权不可持久化：$uri", android.widget.Toast.LENGTH_LONG).show()
        }
    }

    override fun onResume() {
        super.onResume()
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

    /**
     * 发起麦克风授权（带 5s 节流）。
     *
     * 【实测缺陷】onCreate 与紧随的 onResume 都会走到这里，
     * 连发两次 RequestPermission 会让第二个请求顶掉第一个，
     * 对话框直接消失（权限留下未授权状态）—— 节流是必须的。
     */
    private fun ensureMicGranted() {
        if (hasMic) return
        val now = System.currentTimeMillis()
        if (now - lastPermissionPromptMs < PERMISSION_PROMPT_THROTTLE_MS) return
        lastPermissionPromptMs = now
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
            Log.w("AutoStart", "启动失败: ${it.message}")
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
        if (hasOverlay && !PetService.isRunning.value && !probeExclusive) {
            if (hasMic) autoStartPet()
            else ensureMicGranted()
        }

        // 仅 Debug 构建：门禁 G-02 的机器可测入口
        // adb shell am start -n com.naoacrtoc.app/.MainActivity --ez pet_autostart true
        // Debug 注入文本驱动的生产会话：--es petsay "你好"（服务转发给 PetService）
        if (com.naoacrtoc.app.BuildConfig.DEBUG) {
            val petsay = intent?.getStringExtra("petsay")
            if (!petsay.isNullOrEmpty()) {
                startService(
                    Intent(this, PetService::class.java).putExtra("petsay", petsay),
                )
            }
        }
        if (com.naoacrtoc.app.BuildConfig.DEBUG && intent?.getBooleanExtra("pet_autostart", false) == true) {
            startService(Intent(this, PetService::class.java))
        }

        // 仅 Debug 构建：语音引擎自检（G-03-001/002/003）
        // adb shell am start -n com.naoacrtoc.app/.MainActivity --ez selftest true
        if (com.naoacrtoc.app.BuildConfig.DEBUG && intent?.getBooleanExtra("selftest", false) == true) {
            lifecycleScope.launch {
                com.naoacrtoc.app.speech.SpeechSelfTest.runAll(applicationContext)
            }
        }

        // 仅 Debug 构建：性能探针（真机）
        // adb shell am start -n com.naoacrtoc.app/.MainActivity --ez perf true
        if (com.naoacrtoc.app.BuildConfig.DEBUG && intent?.getBooleanExtra("perf", false) == true) {
            lifecycleScope.launch {
                com.naoacrtoc.app.speech.PerfProbe.run(applicationContext)
            }
        }

        // 仅 Debug 构建：TTS 引擎横向对比
        // adb shell am start -n com.naoacrtoc.app/.MainActivity --ez ttsbench true
        if (com.naoacrtoc.app.BuildConfig.DEBUG && intent?.getBooleanExtra("ttsbench", false) == true) {
            lifecycleScope.launch { com.naoacrtoc.app.speech.TtsBench.run(applicationContext) }
        }

        // 仅 Debug 构建：TTS 质量（ASR 回环 CER）
        // adb shell am start -n com.naoacrtoc.app/.MainActivity --ez ttsquality true
        if (com.naoacrtoc.app.BuildConfig.DEBUG && intent?.getBooleanExtra("ttsquality", false) == true) {
            lifecycleScope.launch { com.naoacrtoc.app.speech.TtsQuality.run(applicationContext) }
        }

        // 仅 Debug 构建：流式 vs 阻塞 首字延迟对比
        // adb shell am start -n com.naoacrtoc.app/.MainActivity --ez streamprobe true
        if (com.naoacrtoc.app.BuildConfig.DEBUG && intent?.getBooleanExtra("streamprobe", false) == true) {
            lifecycleScope.launch { com.naoacrtoc.app.speech.StreamTtsProbe.run(applicationContext) }
        }

        // 仅 Debug 构建：句级流水线收益探针
        // adb shell am start -n com.naoacrtoc.app/.MainActivity --ez pipelineprobe true
        if (com.naoacrtoc.app.BuildConfig.DEBUG && intent?.getBooleanExtra("pipelineprobe", false) == true) {
            lifecycleScope.launch { com.naoacrtoc.app.speech.PipelineProbe.run(applicationContext) }
        }

        // 仅 Debug 构建：端到端实时对话（需要真实麦克风输入）
        // adb shell am start -n com.naoacrtoc.app/.MainActivity --ez convtest true
        if (com.naoacrtoc.app.BuildConfig.DEBUG && intent?.getBooleanExtra("convtest", false) == true) {
            lifecycleScope.launch {
                val e = com.naoacrtoc.app.conversation.ConversationEngine(
                    context = applicationContext,
                    scope = lifecycleScope,
                    onState = { st -> AppLog.i("ConvTest", "状态 → $st") },
                    onHeard = { AppLog.i("ConvTest", "听到: [$it]") },
                    onAnswer = { AppLog.i("ConvTest", "回答: [$it]") },
                )
                if (e.init()) {
                    AppLog.i("ConvTest", "引擎就绪，8 秒后自动开始一轮对话")
                    kotlinx.coroutines.delay(8_000)
                    e.startListening()
                }
            }
        }

        // 仅 Debug 构建：端到端链路（注入音频自举，无需真人说话）
        // adb shell am start -n com.naoacrtoc.app/.MainActivity --ez convinject true --es q "你好"
        if (com.naoacrtoc.app.BuildConfig.DEBUG && intent?.getBooleanExtra("convinject", false) == true) {
            val q = intent?.getStringExtra("q") ?: "你好，你叫什么名字"
            lifecycleScope.launch {
                com.naoacrtoc.app.conversation.InjectedConversation(applicationContext).run(q)
            }
        }

        // 仅 Debug 构建：prefill 性能探针（分辨冷启动 vs 批处理失效）
        // adb shell am start -n com.naoacrtoc.app/.MainActivity --ez prefillprobe true
        if (com.naoacrtoc.app.BuildConfig.DEBUG && intent?.getBooleanExtra("prefillprobe", false) == true) {
            lifecycleScope.launch { com.naoacrtoc.app.speech.PrefillProbe.run(applicationContext) }
        }

        // 仅 Debug 构建：prefill 线程扩展性扫描
        // adb shell am start -n com.naoacrtoc.app/.MainActivity --ez prefillthreads true
        if (com.naoacrtoc.app.BuildConfig.DEBUG && intent?.getBooleanExtra("prefillthreads", false) == true) {
            lifecycleScope.launch { com.naoacrtoc.app.speech.PrefillThreads.run(applicationContext) }
        }

        // 仅 Debug 构建：量化格式横向对比（KleidiAI 是否真能加速）
        // adb shell am start -n com.naoacrtoc.app/.MainActivity --ez quantbench true
        if (com.naoacrtoc.app.BuildConfig.DEBUG && intent?.getBooleanExtra("quantbench", false) == true) {
            lifecycleScope.launch { com.naoacrtoc.app.speech.QuantBench.run(applicationContext) }
        }

        // 仅 Debug 构建：多轮对话 KV 前缀缓存验证
        // adb shell am start -n com.naoacrtoc.app/.MainActivity --ez kvprobe true
        if (com.naoacrtoc.app.BuildConfig.DEBUG && intent?.getBooleanExtra("kvprobe", false) == true) {
            lifecycleScope.launch { com.naoacrtoc.app.speech.KvProbe.run(applicationContext) }
        }

        // 仅 Debug 构建：LLM 候选基准（候选 GGUF 先 adb push 到 files/llmbench/）
        // adb shell am start -n com.naoacrtoc.app/.MainActivity --ez llmbench true
        if (com.naoacrtoc.app.BuildConfig.DEBUG && intent?.getBooleanExtra("llmbench", false) == true) {
            lifecycleScope.launch { com.naoacrtoc.app.llm.LlmBench.run(applicationContext) }
        }

        // 仅 Debug 构建：悬浮窗生命周期压力测试（复现「点几下 → 黑屏」）
        // 仅 Debug 构建：VAD 时序诊断（验证录音能否正确切分）
        // adb shell am start -n com.naoacrtoc.app/.MainActivity --ez vadtiming true
        if (com.naoacrtoc.app.BuildConfig.DEBUG && intent?.getBooleanExtra("vadtiming", false) == true) {
            lifecycleScope.launch { com.naoacrtoc.app.speech.VadTiming.run(this@MainActivity) }
        }

        // 仅 Debug 构建：小模型退化测试（首个 token 即 EOS → 空回答）
        // adb shell am start -n com.naoacrtoc.app/.MainActivity --ez degenerate true
        if (com.naoacrtoc.app.BuildConfig.DEBUG && intent?.getBooleanExtra("degenerate", false) == true) {
            lifecycleScope.launch { com.naoacrtoc.app.speech.DegenerateProbe.run(applicationContext) }
        }

        // 仅 Debug 构建：声学回环测试（手机自播自录，判定 ASR 对真实录音是否可用）
        // adb shell am start -n com.naoacrtoc.app/.MainActivity --ez loopback true
        if (com.naoacrtoc.app.BuildConfig.DEBUG && intent?.getBooleanExtra("loopback", false) == true) {
            val say = intent?.getStringExtra("say") ?: "你好你叫什么名字"
            lifecycleScope.launch { com.naoacrtoc.app.speech.AcousticLoopback.run(this@MainActivity, say) }
        }

        // 仅 Debug 构建：VAD 阈值实测校准（不再猜阈值）
        // adb shell am start -n com.naoacrtoc.app/.MainActivity --ez vadcal true
        if (com.naoacrtoc.app.BuildConfig.DEBUG && intent?.getBooleanExtra("vadcal", false) == true) {
            lifecycleScope.launch { com.naoacrtoc.app.speech.VadCal.run(this@MainActivity) }
        }

        // 仅 Debug 构建：VAD A/B（Silero vs EnergyVad，R-16 取证）
        // adb shell am start -n com.naoacrtoc.app/.MainActivity --ez vadab true
        if (com.naoacrtoc.app.BuildConfig.DEBUG && intent?.getBooleanExtra("vadab", false) == true) {
            val say = intent?.getStringExtra("say") ?: "你好你叫什么名字"
            lifecycleScope.launch { com.naoacrtoc.app.speech.VadProbe.run(this@MainActivity, say) }
        }

        // 仅 Debug 构建：真实麦克风录音（两步闭环验证第一步）
        // adb shell am start -n com.naoacrtoc.app/.MainActivity --ez micrecord true --ei sec 10
        if (com.naoacrtoc.app.BuildConfig.DEBUG && intent?.getBooleanExtra("micrecord", false) == true) {
            val sec = intent?.getIntExtra("sec", 10) ?: 10
            val nm = intent?.getStringExtra("name") ?: "mic"
            lifecycleScope.launch { com.naoacrtoc.app.speech.MicRecord.run(this@MainActivity, sec, nm) }
        }

        // 仅 Debug 构建：麦克风 AudioSource 选型（VOICE_RECOGNITION 可能过度预处理）
        // adb shell am start -n com.naoacrtoc.app/.MainActivity --ez srctest true
        if (com.naoacrtoc.app.BuildConfig.DEBUG && intent?.getBooleanExtra("srctest", false) == true) {
            lifecycleScope.launch { com.naoacrtoc.app.speech.SrcTest.run(this@MainActivity) }
        }

        // 仅 Debug 构建：麦克风信号实测（区分「没声音」与「阈值太高」）
        // adb shell am start -n com.naoacrtoc.app/.MainActivity --ez micprobe true
        if (com.naoacrtoc.app.BuildConfig.DEBUG && intent?.getBooleanExtra("micprobe", false) == true) {
            lifecycleScope.launch { com.naoacrtoc.app.speech.MicProbe.run(this@MainActivity) }
        }

        // 仅 Debug 构建：完整闭环门禁（注入音频，无需真人说话）
        // adb shell am start -n com.naoacrtoc.app/.MainActivity --ez petloop true
        if (com.naoacrtoc.app.BuildConfig.DEBUG && intent?.getBooleanExtra("petloop", false) == true) {
            val wavN = intent?.getStringExtra("wav")
            val forcedQ = intent?.getStringExtra("q")
            val fe = intent?.getBooleanExtra("forceempty", false) == true
            lifecycleScope.launch { com.naoacrtoc.app.pet.PetLoop.run(this@MainActivity, wavN, forcedQ, fe) }
        }

        // 前台路径重启风暴回归
        // adb shell am start -n com.naoacrtoc.app/.MainActivity --ez petstorm true --ei n 8
        if (com.naoacrtoc.app.BuildConfig.DEBUG && intent?.getBooleanExtra("petstorm", false) == true) {
            val n = intent?.getIntExtra("n", 8) ?: 8
            com.naoacrtoc.app.pet.PetStormProbe(this).run(n)
        }
        // 仅 Debug 构建：旧版 startService 压测（保留对比用）
        // adb shell am start -n com.naoacrtoc.app/.MainActivity --ez petstress true --ei n 5
        if (com.naoacrtoc.app.BuildConfig.DEBUG && intent?.getBooleanExtra("petstress", false) == true) {
            val n = intent?.getIntExtra("n", 8) ?: 8
            lifecycleScope.launch {
                kotlinx.coroutines.delay(1500)
                com.naoacrtoc.app.pet.PetStress.run(this@MainActivity, n)
            }
        }

        setContent {
            MaterialTheme {
                Column(
                    modifier = Modifier.fillMaxSize().padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Text("naoacrtoc 桌面宠物", style = MaterialTheme.typography.headlineSmall)
                    Text("完全离线语音对话 · llama.cpp + sherpa-onnx")

                    // 主界面标签页（用户拍板）：与悬浮窗共用 PetPages 组件；
                    // 历史来自 PetService.sharedEngine（服务预载后自动就绪）。
                    // 高度固定，页内自带滚动；加功能=PetPages.pages 注册表加一行。
                    androidx.compose.ui.viewinterop.AndroidView(
                        factory = { ctx ->
                            // activity 传入：API<30 的 READ 权限请求需要 Activity 上下文（ADR-015）
                            com.naoacrtoc.app.pet.PetPages(ctx, activity = this@MainActivity).also { pp ->
                                onPageHost = pp
                            }.build()
                        },
                        modifier = Modifier.fillMaxWidth().height(430.dp),
                    )
                    DisposableEffect(Unit) { onDispose { onPageHost?.dispose(); onPageHost = null } }

                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            PermissionRow(
                                "悬浮窗权限", hasOverlay,
                                "系统悬浮窗权限",
                                onRequest = {
                                    overlayLauncher.launch(
                                        Intent(
                                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                            Uri.parse("package:$packageName"),
                                        )
                                    )
                                },
                            )
                            PermissionRow(
                                "麦克风权限", hasMic,
                                "语音输入权限",
                                onRequest = { micLauncher.launch(Manifest.permission.RECORD_AUDIO) },
                            )

                            Spacer(Modifier.height(8.dp))

                            // 注意：这两个按钮原来用 fillMaxSize()，各占满整个
                            // 剩余空间并互相重叠，点哪都像点在「开启」上 ——
                            // 连点会反复触发 startService，是崩溃重启循环的触发器之一。
                            // 改为固定高度并让「停止」只在服务运行时可用。
                            var petRunning by remember { mutableStateOf(false) }
                            LaunchedEffect(Unit) {
                                petRunning = PetService.isRunning.value
                            }
                            // 注意：点击处理已完全下沉到 PetService 自己
                            // （handlePetTap → ConversationEngine）。
                            // 这里**不再**注册任何点击回调 ——
                            // Activity 可能长期存活而不销毁，注册的回调会
                            // 变成「吃掉点击的空壳」，导致点了没反应（实测踩过）。

                            Button(
                                onClick = {
                                    if (!petRunning) {
                                        runCatching {
                                            startService(Intent(this@MainActivity, PetService::class.java))
                                        }.onFailure {
                                            Log.w("PetStart", "启动服务失败: ${it.message}")
                                        }
                                    }
                                },
                                enabled = hasOverlay && hasMic && !petRunning,
                                modifier = Modifier.fillMaxWidth().height(52.dp),
                            ) {
                                Text(
                                    when {
                                        !hasOverlay || !hasMic -> "请先授予权限"
                                        petRunning -> "宠物运行中"
                                        else -> "开启桌面宠物"
                                    }
                                )
                            }

                            OutlinedButton(
                                onClick = {
                                    stopService(Intent(this@MainActivity, PetService::class.java))
                                },
                                enabled = petRunning,
                                modifier = Modifier.fillMaxWidth().height(52.dp),
                            ) { Text("停止") }

                            Text(
                                "注意：启动顺序固定为「悬浮窗可见 → 前台服务」，\n" +
                                    "这是 Android 15+ 的硬约束（ADR-001）。",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
            }
        }
    }

    @androidx.compose.runtime.Composable
    private fun PermissionRow(
        title: String,
        granted: Boolean,
        desc: String,
        onRequest: () -> Unit,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("$title：${if (granted) "已授予" else "未授予"}")
                Text(desc, style = MaterialTheme.typography.bodySmall)
            }
            Spacer(Modifier.width(8.dp))
            if (!granted) OutlinedButton(onClick = onRequest) { Text("授予") }
        }
    }
}