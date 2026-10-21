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
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import java.io.File
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/**
 * 设置页（Compose M3 重写）。
 *
 * 分组：权限状态 / 模型加载 / 模型加载参数 / 声音引擎（VITS 参数）/ 关于。
 * 状态行 2s 轮询（悬浮窗/麦克风/当前模型/Download/Models 便捷列表）；
 * 参数输入框的值走 rememberSaveable 且**不**被轮询覆写。
 * ADR-015 零授权主线：浏览文件选择模型（SAF DocumentsUI + EXTRA_INITIAL_URI 直达 Download/Models）。
 */
@Composable
fun SettingsScreen() {
    val ctx = LocalContext.current
    var overlayOk by remember { mutableStateOf(Settings.canDrawOverlays(ctx)) }
    var micOk by remember { mutableStateOf(false) }
    var modelLabel by remember { mutableStateOf<String?>(null) }
    var models by remember { mutableStateOf<List<File>>(emptyList()) }
    var refreshTick by remember { mutableIntStateOf(0) }

    // 参数输入框：rememberSaveable（切页不丢）；初值取自 Prefs，只写不轮询覆写
    var sidV by rememberSaveable { mutableStateOf(Prefs.speakerId(ctx).toString()) }
    var speedV by rememberSaveable { mutableStateOf(fmt(Prefs.speed(ctx))) }
    var nseV by rememberSaveable { mutableStateOf(fmt(Prefs.noiseScale(ctx))) }
    var nseWV by rememberSaveable { mutableStateOf(fmt(Prefs.noiseScaleW(ctx))) }
    var nctxV by rememberSaveable { mutableStateOf(Prefs.nCtx(ctx).toString()) }
    var thrV by rememberSaveable { mutableStateOf(Prefs.nThreads(ctx).toString()) }
    var asrLangV by rememberSaveable { mutableStateOf(Prefs.asrLanguage(ctx)) }

    LaunchedEffect(Unit) {
        while (isActive) {
            overlayOk = Settings.canDrawOverlays(ctx)
            micOk = ContextCompat.checkSelfPermission(
                ctx, Manifest.permission.RECORD_AUDIO,
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            modelLabel = Prefs.modelSourceName(ctx)
            models = Prefs.listDownloadModels()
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
            .padding(horizontal = 16.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // ── 权限状态 ──
        SettingGroup("权限状态") {
            SettingRow(
                title = "悬浮窗权限",
                sub = "点击去系统设置授权（桌面宠物必需）",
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
                sub = "语音输入权限",
                status = if (micOk) "已授予" else "未授予",
                statusOk = micOk,
                onClick = {
                    if (!micOk) micLauncher.launch(Manifest.permission.RECORD_AUDIO)
                },
            )
        }

        // ── 模型加载 ──
        SettingGroup("模型加载") {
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
                sub = "系统文件管理器（零授权，任意 .gguf 均可选）",
                onClick = { pickModel.launch(arrayOf("*/*")) },
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            if (models.isEmpty()) {
                SettingRow(
                    title = "Download/Models 便捷列表",
                    sub = "（无授权或目录为空；零授权请直接点上方「浏览文件选择模型…」）",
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

        // ── 模型加载参数 ──
        SettingGroup("模型加载参数") {
            FieldRow("nCtx（上下文长度 256..8192，默认 1024）", nctxV, KeyboardType.Number) { nctxV = it }
            FieldRow("线程数（1..8，默认 4）", thrV, KeyboardType.Number) { thrV = it }
        }

        // ── 声音引擎（VITS 参数）──
        SettingGroup("声音引擎（VITS 参数）") {
            FieldRow("speakerId（0..173）", sidV, KeyboardType.Number) { sidV = it }
            FieldRow("语速（0.5-2.0）", speedV, KeyboardType.Decimal) { speedV = it }
            FieldRow("noiseScale（越小越稳）", nseV, KeyboardType.Decimal) { nseV = it }
            FieldRow("noiseScaleW", nseWV, KeyboardType.Decimal) { nseWV = it }
        }

        // ── 语音识别 ──
        SettingGroup("语音识别") {
            val multiReady = File(ctx.filesDir, "models/asr/multi/encoder.int8.onnx").isFile ||
                File(ctx.getExternalFilesDir(null), "models/asr/multi/encoder.int8.onnx").isFile
            SettingRow(
                title = "识别语言（英文对话）",
                sub = when {
                    asrLangV == "multi" && multiReady ->
                        "中英双语 zipformer（转写含英文，约 72MB）— 点击切回仅中文"
                    asrLangV == "multi" -> "双语模型未就位，会话将回落中文档 — 点击切回仅中文"
                    multiReady -> "仅中文 — 点击切换为中英双语（下次会话生效）"
                    else -> "仅中文（双语模型未安装：需 APK 内含 asr/multi 或 adb 推送）"
                },
                onClick = {
                    val next = if (asrLangV == "multi") "zh" else "multi"
                    asrLangV = next
                    Prefs.setAsrLanguage(ctx, next)
                    val shown = if (next == "multi") "中英双语" else "仅中文"
                    Toast.makeText(ctx, "识别语言→${shown}（下次会话生效）", Toast.LENGTH_SHORT).show()
                },
            )
        }

        // ── 聊天记录 ──
        SettingGroup("聊天记录") {
            SettingRow(
                title = "清空聊天记录",
                sub = "清空不可恢复（按钮小、无确认；手抖自负）",
                onClick = {
                    com.naoacrtoc.app.engine.AppEngines.clearHistory(ctx)
                    Toast.makeText(ctx, "已清空聊天记录", Toast.LENGTH_SHORT).show()
                },
            )
        }

        Button(
            onClick = {
                val sid = sidV.toIntOrNull()?.coerceIn(0, 173) ?: 0
                Prefs.setSpeakerId(ctx, sid)
                Prefs.setSpeed(ctx, speedV.numOr(1.0f, 0.5f, 2.0f))
                Prefs.setNoiseScale(ctx, nseV.numOr(0.3f, 0.05f, 1.0f))
                Prefs.setNoiseScaleW(ctx, nseWV.numOr(0.3f, 0.05f, 1.0f))
                nctxV.toIntOrNull()?.let { Prefs.setNCtx(ctx, it) }
                thrV.toIntOrNull()?.let { Prefs.setNThreads(ctx, it) }
                Toast.makeText(
                    ctx,
                    "已保存：sid=$sid nCtx=${Prefs.nCtx(ctx)} threads=${Prefs.nThreads(ctx)}",
                    Toast.LENGTH_SHORT,
                ).show()
            },
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp),
        ) {
            Text("保存全部参数（下次会话生效）", style = MaterialTheme.typography.labelLarge)
        }

        // ── 关于 ──
        SettingGroup("关于") {
            SettingRow(title = "版本", sub = BuildConfig.VERSION_NAME)
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            SettingRow(title = "引擎", sub = "llama.cpp（自编译）+ sherpa-onnx（离线 ASR/TTS）")
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            SettingRow(title = "隐私", sub = "完全离线：语音输入、推理、语音输出均不出设备")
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
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(start = 4.dp, top = 4.dp),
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

/** 参数输入行：label 作说明文案，OutlinedTextField 走 M3 默认 token 色 */
@Composable
private fun FieldRow(label: String, value: String, keyboardType: KeyboardType, onValue: (String) -> Unit) {
    Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(4.dp))
        OutlinedTextField(
            value = value,
            onValueChange = onValue,
            singleLine = true,
            shape = MaterialTheme.shapes.small,
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
            colors = OutlinedTextFieldDefaults.colors(),
            keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp),
        )
    }
}

// ================= 工具 =================

private fun fmt(v: Float): String = String.format(Locale.US, "%.2f", v)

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
