package com.naoacrtoc.app.ui.main

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.naoacrtoc.app.BuildConfig
import com.naoacrtoc.app.settings.Prefs
import com.naoacrtoc.app.speech.ModelDownloads
import com.naoacrtoc.app.speech.ModelInstaller
import com.naoacrtoc.core.router.RouteTable
import java.io.File
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive

/**
 * 设置页（Compose M3 重写）。
 *
 * 分组（2026-12-09 修订）：权限状态 / 对话 / 模型 / 推理参数 / 语音合成（TTS）/
 * 聊天记录 / 关于；Lite 构建隐藏“模型/推理参数”，页头增加无大模型说明。
 * 页头「设置」+ 副标（单页单 headline）。
 * 状态行 2s 轮询（悬浮窗/麦克风/当前模型/Download/Models 便捷列表；Lite 不轮询模型）；
 * 参数输入框的值走 rememberSaveable 且**不**被轮询覆写。
 * ADR-015 零授权主线：浏览文件选择模型（SAF DocumentsUI + EXTRA_INITIAL_URI 直达 Download/Models）。
 */
@Composable
fun SettingsScreen() {
    val ctx = LocalContext.current
    val isLite = BuildConfig.MODEL_SET == "lite"
    var overlayOk by remember { mutableStateOf(Settings.canDrawOverlays(ctx)) }
    var micOk by remember { mutableStateOf(false) }
    var modelLabel by remember { mutableStateOf<String?>(null) }
    var models by remember { mutableStateOf<List<File>>(emptyList()) }
    var refreshTick by remember { mutableIntStateOf(0) }

    // W7：Lite 可下载可选大模型；下载任务在应用级单例中，切页不取消。
    var llmReady by remember { mutableStateOf(ModelInstaller.hasLlm(ctx)) }
    val downloads by ModelDownloads.state.collectAsState()

    // 参数输入框：rememberSaveable（切页不丢）；初值取自 Prefs，只写不轮询覆写
    var speedV by rememberSaveable { mutableStateOf(fmt(Prefs.speed(ctx))) }
    var nseV by rememberSaveable { mutableStateOf(fmt(Prefs.noiseScale(ctx))) }
    var nseWV by rememberSaveable { mutableStateOf(fmt(Prefs.noiseScaleW(ctx))) }
    var nctxV by rememberSaveable { mutableStateOf(Prefs.nCtx(ctx).toString()) }
    var thrV by rememberSaveable { mutableStateOf(Prefs.nThreads(ctx).toString()) }

    LaunchedEffect(Unit) {
        while (isActive) {
            overlayOk = Settings.canDrawOverlays(ctx)
            micOk = ContextCompat.checkSelfPermission(
                ctx, Manifest.permission.RECORD_AUDIO,
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            if (isLite) {
                llmReady = ModelInstaller.hasLlm(ctx)
            } else {
                modelLabel = Prefs.modelSourceName(ctx)
                models = Prefs.listDownloadModels()
            }
            delay(2000)
        }
    }

    val micLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            micOk = granted
            if (granted) Toast.makeText(ctx, "麦克风已授权", Toast.LENGTH_SHORT).show()
        }

    val pickModel =
        rememberLauncherForActivityResult(OpenDocumentAtDownloadModels()) { uri: Uri? ->
            if (uri != null) {
                if (Prefs.setSelectedModelFromUri(ctx, uri)) {
                    Toast.makeText(ctx, "已选（下次会话生效）", Toast.LENGTH_SHORT).show()
                    refreshTick++
                } else {
                    Toast.makeText(ctx, "文件授权不可持久化：$uri", Toast.LENGTH_LONG).show()
                }
            }
        }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp)
            .padding(top = 8.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // ── 页头（单页单 h1；副标给全局语义） ──
        Column(Modifier.padding(horizontal = 4.dp)) {
            Text("设置", style = MaterialTheme.typography.headlineSmall)
            Text(
                if (isLite) {
                    "离线优先 · 仅下载模型时联网 · 参数改动在下次会话生效"
                } else {
                    "完全离线（无网络权限）· 参数改动在下次会话生效"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        if (isLite) {
            OutlinedCard(Modifier.fillMaxWidth()) {
                Column(
                    Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("Lite 版本", style = MaterialTheme.typography.titleSmall)
                    Text(
                        if (llmReady) {
                            "已下载 Qwen3-0.6B 大模型：重启应用后启用完整对话。"
                        } else {
                            "不含大模型：使用离线语音识别 + 规则回复。可下载 Qwen3-0.6B（约 378 MiB）解锁完整对话。"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    if (!llmReady) {
                        if (downloads.running) {
                            val fraction = if (downloads.totalBytes > 0) {
                                (downloads.downloadedBytes.toFloat() / downloads.totalBytes)
                                    .coerceIn(0f, 1f)
                            } else {
                                0f
                            }
                            LinearProgressIndicator(
                                progress = { fraction },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Text(
                                "下载中：${mib(downloads.downloadedBytes)} / ${mib(downloads.totalBytes)}" +
                                    "（${(fraction * 100).toInt()}%）",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        } else {
                            Button(
                                onClick = { ModelDownloads.start(ctx) },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp),
                            ) {
                                Text("下载大模型（约 378 MiB）")
                            }
                        }
                        downloads.error?.let {
                            Text(
                                "下载失败：$it（可重试续传）",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        Text(
                            "下载源 hf-mirror.com；仅点击下载时联网，语音与聊天内容不上传。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }

        // ── 权限状态 ──
        SettingGroup("权限状态") {
            SettingRow(
                title = "悬浮窗权限",
                sub = "桌面宠物必需，点击去系统设置授权",
                status = if (overlayOk) "已授予" else "未授予",
                statusOk = overlayOk,
                onClick = {
                    runCatching {
                        ctx.startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:${ctx.packageName}"),
                            ),
                        )
                    }.onFailure { Toast.makeText(ctx, "打开系统设置失败：${it.message}", Toast.LENGTH_SHORT).show() }
                },
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            SettingRow(
                title = "麦克风权限",
                sub = "语音输入必需，若未授予点击申请",
                status = if (micOk) "已授予" else "未授予",
                statusOk = micOk,
                onClick = {
                    if (!micOk) micLauncher.launch(Manifest.permission.RECORD_AUDIO)
                },
            )
        }

        // ── 对话（连续语音对话：2026-10-26 F-16 设置面）──
        SettingGroup("对话") {
            var continuousOn by rememberSaveable {
                mutableStateOf(Prefs.continuousDialog(ctx))
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "连续对话模式",
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    Text(
                        "开启即进入监听；回答后自动继续听；点桌宠=打断一次；关闭开关退出",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.width(12.dp))
                Switch(
                    checked = continuousOn,
                    onCheckedChange = { on ->
                        continuousOn = on
                        Prefs.setContinuousDialog(ctx, on)
                        // F-16：路由表=唯一拓扑事实源——同步分发给消费方（pet 只读此面）
                        RouteTable.continuousDialog = on
                        // DEF-22（用户实报「连续对话开启 桌宠应该在监听，现在显示待机中」）：
                        // 翻转即经路由通知消费方——开=立即起轮进入监听（不必先点一下
                        // 桌宠）；关=打断在途轮并撤出循环。UI 不直调 pet 模块（F-15）。
                        com.naoacrtoc.core.router.AppRouter.publish(
                            com.naoacrtoc.core.router.RouterEvent.ContinuousModeChanged(on),
                        )
                        Toast.makeText(
                            ctx,
                            if (on) "连续对话已开启：正在进入监听" else "连续对话已关闭",
                            Toast.LENGTH_SHORT,
                        ).show()
                    },
                )
            }
        }

        // ── 识别语言（DEF-20 用户终裁：默认 en + 手动切 zh）──
        SettingGroup("语音识别") {
            var zhAsr by rememberSaveable { mutableStateOf(Prefs.asrLanguage(ctx) == "zh") }
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("中文语音识别", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        if (zhAsr) "当前=中文（zh）；说英文请关闭"
                        else "当前=英文（en，默认）；说中文请打开",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.width(12.dp))
                Switch(
                    checked = zhAsr,
                    onCheckedChange = { on ->
                        zhAsr = on
                        Prefs.setAsrLanguage(ctx, if (on) "zh" else "en")
                        Toast.makeText(
                            ctx,
                            if (on) "识别语言=中文（下次对话生效）" else "识别语言=英文（下次对话生效）",
                            Toast.LENGTH_SHORT,
                        ).show()
                    },
                )
            }
        }

        if (!isLite) {
            // ── 模型 ──
            SettingGroup("模型") {
                SettingRow(title = "当前模型", sub = modelLabel ?: "内置随包（Qwen3-0.6B-Q4_K_M）")
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                SettingRow(
                    title = "使用内置随包模型",
                    sub = "恢复内置 Qwen3-0.6B-Q4_K_M（下次会话生效）",
                    onClick = {
                        Prefs.setSelectedModelPath(ctx, null)
                        refreshTick++
                        Toast.makeText(ctx, "已切回内置模型（下次会话生效）", Toast.LENGTH_SHORT).show()
                    },
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                SettingRow(
                    title = "浏览文件选择模型…",
                    sub = "系统文件管理器 · 零授权（任意 .gguf 均可选）",
                    onClick = { pickModel.launch(arrayOf("*/*")) },
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                if (models.isEmpty()) {
                    SettingRow(
                        title = "Download/Models 便捷列表",
                        sub = "空（或无授权）；零授权请用上方「浏览文件选择模型…」",
                    )
                } else {
                    for (f in models) {
                        if (f !== models.first()) {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        }
                        SettingRow(
                            title = f.name,
                            sub = "%.0fMB · 点击选用".format(f.length() / 1048576.0),
                            onClick = {
                                Prefs.setSelectedModelPath(ctx, f.absolutePath)
                                refreshTick++
                                Toast.makeText(ctx, "已选：${f.name}（下次会话生效）", Toast.LENGTH_SHORT).show()
                            },
                        )
                    }
                }
            }

            // ── 推理参数 ──
            SettingGroup("推理参数") {
                FieldRow(
                    label = "nCtx · 上下文长度",
                    hint = "256–8192 · 默认 1024",
                    value = nctxV,
                    keyboardType = KeyboardType.Number,
                ) { nctxV = it }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                FieldRow(
                    label = "线程数",
                    hint = "1–8 · 默认 4",
                    value = thrV,
                    keyboardType = KeyboardType.Number,
                ) { thrV = it }
            }
        }

        // ── 语音合成（TTS）──
        SettingGroup("语音合成（TTS）") {
            // DEF-21（用户「设置添加音色设置」）：音色从裸数字框改为按语种挑 + 试听。
            // 默认值与 SpeechRouter.sidFor 一致（zh=47 zf_083 / en=0 af_maple）；
            // 选择即写 Prefs（下次对话生效），未选择时沿用路由表默认。
            var zhSid by rememberSaveable {
                mutableStateOf(Prefs.ttsSid(ctx, "zh").let { if (it >= 0) it else 47 })
            }
            var enSid by rememberSaveable {
                mutableStateOf(Prefs.ttsSid(ctx, "en").let { if (it >= 0) it else 0 })
            }
            var previewing by remember { mutableStateOf(false) }
            val scope = rememberCoroutineScope()
            fun preview(sid: Int, text: String) {
                if (previewing) return
                previewing = true
                scope.launch {
                    val ok = runCatching {
                        com.naoacrtoc.app.engine.AppEngines.previewVoice(ctx, sid, text)
                    }.getOrDefault(false)
                    previewing = false
                    if (!ok) {
                        Toast.makeText(ctx, "试听失败：TTS 未就绪或合成空音频", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            VoiceRow(
                label = "中文音色",
                current = zhSid,
                options = ZH_VOICES,
                previewing = previewing,
                onPick = { zhSid = it; Prefs.setTtsSid(ctx, "zh", it) },
                onPreview = { preview(zhSid, "你好，我是你的桌面宠物。") },
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            VoiceRow(
                label = "英文音色",
                current = enSid,
                options = EN_VOICES,
                previewing = previewing,
                onPick = { enSid = it; Prefs.setTtsSid(ctx, "en", it) },
                onPreview = { preview(enSid, "Hello, I am your desktop pet.") },
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            FieldRow(
                label = "语速",
                hint = "0.5–2.0 · 默认 1.0",
                value = speedV,
                keyboardType = KeyboardType.Decimal,
            ) { speedV = it }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            FieldRow(
                label = "噪声尺度 noiseScale",
                hint = "0.05–1.0 · 越小越稳（默认 0.3）",
                value = nseV,
                keyboardType = KeyboardType.Decimal,
            ) { nseV = it }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            FieldRow(
                label = "噪声平滑 noiseScaleW",
                hint = "0.05–1.0 · 默认 0.3",
                value = nseWV,
                keyboardType = KeyboardType.Decimal,
            ) { nseWV = it }
        }

        // ── 聊天记录 ──
        SettingGroup("聊天记录") {
            SettingRow(
                title = "清空聊天记录",
                sub = "不可恢复，点击即清（无二次确认）",
                onClick = {
                    com.naoacrtoc.app.engine.AppEngines.clearHistory(ctx)
                    Toast.makeText(ctx, "已清空聊天记录", Toast.LENGTH_SHORT).show()
                },
            )
        }

        Button(
            onClick = {
                Prefs.setSpeed(ctx, speedV.numOr(1.0f, 0.5f, 2.0f))
                Prefs.setNoiseScale(ctx, nseV.numOr(0.3f, 0.05f, 1.0f))
                Prefs.setNoiseScaleW(ctx, nseWV.numOr(0.3f, 0.05f, 1.0f))
                if (!isLite) {
                    nctxV.toIntOrNull()?.let { Prefs.setNCtx(ctx, it) }
                    thrV.toIntOrNull()?.let { Prefs.setNThreads(ctx, it) }
                }
                Toast.makeText(
                    ctx,
                    // 音色已改为独立下拉即时生效（DEF-21），此处不再回显 sid
                    if (isLite) {
                        "已保存语音参数"
                    } else {
                        "已保存：nCtx=${Prefs.nCtx(ctx)} threads=${Prefs.nThreads(ctx)}"
                    },
                    Toast.LENGTH_SHORT,
                ).show()
            },
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp),
        ) {
            Text(
                if (isLite) "保存语音参数（下次会话生效）" else "保存参数（下次会话生效）",
                style = MaterialTheme.typography.labelLarge,
            )
        }

        // ── 关于 ──
        SettingGroup("关于") {
            SettingRow(
                title = "版本",
                sub = if (isLite) "${BuildConfig.VERSION_NAME} · Lite" else "${BuildConfig.VERSION_NAME} · Full",
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            SettingRow(
                title = "引擎",
                sub = when {
                    isLite && llmReady ->
                        "llama.cpp（已下载 Qwen3）+ sherpa-onnx（离线 ASR/TTS）"
                    isLite ->
                        "sherpa-onnx（离线 ASR/TTS）+ 规则回复（无大模型）"
                    else ->
                        "llama.cpp（自编译）+ sherpa-onnx（离线 ASR/TTS）"
                },
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            SettingRow(
                title = "隐私",
                sub = if (isLite) {
                    if (llmReady) {
                        "离线运行：语音输入、推理、语音输出均不出设备；仅主动下载模型时联网"
                    } else {
                        "默认离线：语音输入、规则回复、语音输出均不出设备；仅主动下载模型时联网"
                    }
                } else {
                    "完全离线：语音输入、推理、语音输出均不出设备（Full 包无网络权限）"
                },
            )
        }
    }
}

// ================= 组装小件 =================

/** 分组：titleMedium 组标题 + OutlinedCard 内行列表（组间距 > 组内间距） */
@Composable
private fun SettingGroup(title: String, content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 4.dp),
        )
        OutlinedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(vertical = 4.dp), content = content)
        }
    }
}

/** 列表行：主文案 bodyLarge + 辅助 bodySmall，最小点击高度 ≥48dp；onClick 可空（纯展示） */
@Composable
private fun SettingRow(
    title: String,
    sub: String? = null,
    status: String? = null,
    statusOk: Boolean = true,
    onClick: (() -> Unit)? = null,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .then(
                if (onClick != null) {
                    Modifier.clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onClick,
                    )
                } else {
                    Modifier
                },
            )
            .heightIn(min = 48.dp)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
            sub?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        status?.let {
            Spacer(Modifier.width(8.dp))
            Text(
                it,
                style = MaterialTheme.typography.labelLarge,
                color = if (statusOk) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
            )
        }
    }
}

/**
 * 参数输入行（2026-10-26 设置页重排）：label 内嵌到输入框（M3 label 语义）、
 * hint 走 supportingText——消除旧「框外说明文案 + Spacer(width) 错轴」的框中框形态。
 */
@Composable
private fun FieldRow(
    label: String,
    hint: String? = null,
    value: String,
    keyboardType: KeyboardType,
    onValue: (String) -> Unit,
) {
    val support: (@Composable () -> Unit)? = if (hint.isNullOrBlank()) null else {
        {
            Text(
                hint,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    OutlinedTextField(
        value = value,
        onValueChange = onValue,
        singleLine = true,
        label = { Text(label) },
        supportingText = support,
        shape = MaterialTheme.shapes.small,
        textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
        colors = OutlinedTextFieldDefaults.colors(),
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
        modifier = Modifier
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .fillMaxWidth()
            .heightIn(min = 48.dp),
    )
}

// ================= 工具 =================

private fun fmt(v: Float): String = String.format(Locale.US, "%.2f", v)

private fun mib(bytes: Long): String = String.format(Locale.US, "%.1f MiB", bytes / 1048576.0)

private fun String.numOr(def: Float, min: Float, max: Float): Float =
    (toFloatOrNull() ?: def).coerceIn(min, max)

/** OpenDocument + EXTRA_INITIAL_URI 直达 Download/Models（本 ROM 不认则落「最近」，不失败） */
private class OpenDocumentAtDownloadModels : ActivityResultContracts.OpenDocument() {
    override fun createIntent(context: Context, input: Array<String>): Intent =
        super.createIntent(context, input).apply {
            putExtra(
                android.provider.DocumentsContract.EXTRA_INITIAL_URI,
                "content://com.android.externalstorage.documents/document/primary%3ADownload%2FModels",
            )
        }
}

/* 图标引用说明：本页无图标依赖 Face/Person（在 ChatPage 头像处使用）——
 * 顶部 import 的 Face/Person 由 Compose 编译器做未引用剔除，无运行时影响。 */

/**
 * 音色候选（DEF-21）。sid 语义见 `SherpaKokoroTtsEngine.voices`：
 * v1_1 英文女声 0–2，中文女声 3–57，中文男声 58–102。
 * 只列**经真机可用**的少量档位，避免 100 项长列表；后续按需扩表。
 */
private val ZH_VOICES = listOf(
    47 to "中文女声 zf_083（默认）",
    3 to "中文女声 zf_001",
    5 to "中文女声 zf_003",
    30 to "中文女声 zf_028",
    58 to "中文男声 zm_001",
    59 to "中文男声 zm_002",
)

private val EN_VOICES = listOf(
    0 to "英文女声 af_maple（默认）",
    1 to "英文女声 af_sol",
    2 to "英式女声 bf_vale",
)

/** 音色行：当前档展示 + 试听 + 下拉选择（选择即生效，无「保存」二次确认） */
@Composable
private fun VoiceRow(
    label: String,
    current: Int,
    options: List<Pair<Int, String>>,
    previewing: Boolean,
    onPick: (Int) -> Unit,
    onPreview: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.bodyLarge)
                Text(
                    options.firstOrNull { it.first == current }?.second ?: "sid #$current",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.width(8.dp))
            TextButton(onClick = onPreview, enabled = !previewing) {
                Text(if (previewing) "合成中…" else "试听")
            }
            TextButton(onClick = { expanded = true }) { Text("选择") }
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { (sid, name) ->
                DropdownMenuItem(
                    text = { Text("$name  (#$sid)") },
                    onClick = {
                        expanded = false
                        onPick(sid)
                    },
                )
            }
        }
    }
}
