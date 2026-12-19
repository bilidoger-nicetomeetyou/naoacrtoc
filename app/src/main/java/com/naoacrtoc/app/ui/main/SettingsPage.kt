package com.naoacrtoc.app.ui.main

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import com.naoacrtoc.core.util.LogPrivacy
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
import androidx.compose.material3.AlertDialog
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.naoacrtoc.app.BuildConfig
import com.naoacrtoc.app.R
import com.naoacrtoc.app.settings.Prefs
import com.naoacrtoc.app.speech.ModelDownloads
import com.naoacrtoc.app.speech.ModelInstaller
import com.naoacrtoc.app.speech.ModelIntegrityChecker
import com.naoacrtoc.core.router.RouteTable
import com.naoacrtoc.core.util.CrashMarkerStore
import java.io.File
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive

private const val TAG = "SettingsPage"

/**
 * 设置页（Compose M3 重写）。
 *
 * 分组（2026-12-19 修订）：模型完整性 / 诊断 / 权限状态 / 对话 / 识别语言 / 模型 / 推理参数 /
 * 语音合成（TTS）/ 聊天记录 / 关于；Lite 构建隐藏“模型/推理参数”，页头增加无大模型说明。
 * 页头「设置」+ 副标（单页单 headline）。
 * 状态行 2s 轮询（悬浮窗/麦克风/通知/当前模型/Download/Models 便捷列表；Lite 不轮询模型）；
 * 参数输入框的值走 rememberSaveable 且**不**被轮询覆写。
 * ADR-015 零授权主线：浏览文件选择模型（SAF DocumentsUI + EXTRA_INITIAL_URI 直达 Download/Models）。
 */
@Composable
fun SettingsScreen() {
    val ctx = LocalContext.current
    val isLite = BuildConfig.MODEL_SET == "lite"
    var overlayOk by remember { mutableStateOf(Settings.canDrawOverlays(ctx)) }
    var micState by remember {
        mutableStateOf(MicPermission.current(ctx))
    }
    var notifState by remember {
        mutableStateOf(NotificationPermission.current(ctx))
    }
    var modelLabel by remember { mutableStateOf<String?>(null) }
    var models by remember { mutableStateOf<List<File>>(emptyList()) }
    var refreshTick by remember { mutableIntStateOf(0) }
    var showClearConfirm by remember { mutableStateOf(false) }
    val crashMarkerFile = remember(ctx) { CrashMarkerStore.fileIn(ctx.filesDir) }
    var crashMarker by remember { mutableStateOf(CrashMarkerStore.read(crashMarkerFile)) }
    var crashMarkerExists by remember { mutableStateOf(CrashMarkerStore.exists(crashMarkerFile)) }

    // ADR-022：Full/Lite 都可在首启语音包之外下载可选大模型；
    // 下载任务在应用级单例中，切页不取消。
    var llmReady by remember { mutableStateOf(ModelInstaller.hasLlm(ctx)) }
    val hasLlmPath = llmReady || modelLabel != null
    val downloads by ModelDownloads.state.collectAsState()
    val integrity by ModelIntegrityChecker.state.collectAsState()
    LaunchedEffect(downloads.finished) {
        if (downloads.finished) llmReady = ModelInstaller.hasLlm(ctx)
    }

    // 下载失败只保存有限类别代码（ModelDownloads 已记录类别日志）；UI 映射本地化通用提示。

    // 参数输入框：rememberSaveable（切页不丢）；初值取自 Prefs，只写不轮询覆写
    var speedV by rememberSaveable { mutableStateOf(fmt(Prefs.speed(ctx))) }
    var nseV by rememberSaveable { mutableStateOf(fmt(Prefs.noiseScale(ctx))) }
    var nseWV by rememberSaveable { mutableStateOf(fmt(Prefs.noiseScaleW(ctx))) }
    var nctxV by rememberSaveable { mutableStateOf(Prefs.nCtx(ctx).toString()) }
    var thrV by rememberSaveable { mutableStateOf(Prefs.nThreads(ctx).toString()) }

    LaunchedEffect(Unit) {
        while (isActive) {
            overlayOk = Settings.canDrawOverlays(ctx)
            micState = MicPermission.current(ctx)
            notifState = NotificationPermission.current(ctx)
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
            micState = MicPermission.current(ctx)
            if (granted) Toast.makeText(ctx, ctx.getString(R.string.settings_mic_granted), Toast.LENGTH_SHORT).show()
        }

    // BO-065：通知权限只在 API 33+ 用户点击申请时请求；通知关闭不阻断主流程/PetService。
    val notificationLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            notifState = NotificationPermission.current(ctx)
            if (granted) {
                Toast.makeText(ctx, ctx.getString(R.string.settings_notification_granted), Toast.LENGTH_SHORT).show()
            }
        }

    // P-C3：永久拒绝后系统不再弹框，只能去应用详情页手动允许麦克风。
    val openAppDetails: () -> Unit = {
        runCatching {
            ctx.startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:${ctx.packageName}"),
                ),
            )
        }.onFailure {
            Log.w(TAG, "open app details failed: code=${LogPrivacy.errorCode(it)}")
            Toast.makeText(ctx, ctx.getString(R.string.settings_open_settings_failed), Toast.LENGTH_SHORT).show()
        }
    }

    val pickModel =
        rememberLauncherForActivityResult(OpenDocumentAtDownloadModels()) { uri: Uri? ->
            if (uri != null) {
                if (Prefs.setSelectedModelFromUri(ctx, uri)) {
                    Toast.makeText(ctx, ctx.getString(R.string.settings_model_selected_generic), Toast.LENGTH_SHORT).show()
                    refreshTick++
                } else {
                    Log.w(TAG, "model URI permission is not persistable: $uri")
                    Toast.makeText(ctx, ctx.getString(R.string.settings_model_uri_failed), Toast.LENGTH_LONG).show()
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
            Text(stringResource(R.string.settings_title), style = MaterialTheme.typography.headlineSmall)
            Text(
                stringResource(
                    if (isLite) R.string.settings_subtitle_lite else R.string.settings_subtitle_full,
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        if (!llmReady || downloads.running) {
            OutlinedCard(Modifier.fillMaxWidth()) {
                Column(
                    Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(stringResource(R.string.settings_lite_title), style = MaterialTheme.typography.titleSmall)
                    Text(
                        stringResource(
                            if (llmReady) R.string.settings_lite_llm_ready else R.string.settings_lite_no_llm,
                        ),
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
                                stringResource(
                                    R.string.settings_downloading,
                                    mib(downloads.downloadedBytes),
                                    mib(downloads.totalBytes),
                                    (fraction * 100).toInt(),
                                ),
                                style = MaterialTheme.typography.bodySmall,
                            )
                            downloadRetryNoticeArgs(downloads)?.let { (retry, max) ->
                                Text(
                                    stringResource(R.string.download_retrying, retry, max),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                            TextButton(
                                onClick = { ModelDownloads.cancel() },
                                modifier = Modifier.heightIn(min = 48.dp),
                            ) {
                                Text(stringResource(R.string.download_cancel_button))
                            }
                        } else {
                            Button(
                                onClick = { ModelDownloads.start(ctx) },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp),
                            ) {
                                Text(
                                    stringResource(
                                        if (downloads.error != null) R.string.setup_retry
                                        else R.string.settings_download_llm,
                                    ),
                                )
                            }
                            TextButton(
                                onClick = { showClearConfirm = true },
                                modifier = Modifier.heightIn(min = 48.dp),
                            ) {
                                Text(stringResource(R.string.download_clear_partial_button))
                            }
                        }
                        downloads.error?.let { code ->
                            Text(
                                stringResource(downloadErrorMessageRes(code)),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        Text(
                            stringResource(R.string.settings_download_source),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }

        // ── 模型完整性（P-C2：仅手动触发、只读离线深检）──
        SettingGroup(stringResource(R.string.settings_group_integrity)) {
            Column(
                Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    stringResource(R.string.settings_integrity_sub),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(
                    onClick = { ModelIntegrityChecker.start(ctx) },
                    enabled = !integrity.running,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp),
                ) {
                    Text(
                        stringResource(
                            if (integrity.running) R.string.settings_integrity_running
                            else R.string.settings_integrity_button,
                        ),
                    )
                }
                if (integrity.running) {
                    TextButton(
                        onClick = { ModelIntegrityChecker.cancel() },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(stringResource(R.string.settings_integrity_cancel))
                    }
                } else {
                    integrity.error?.let { error ->
                        Text(
                            stringResource(modelIntegrityErrorRes(error)),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    integrity.outcome?.let { outcome ->
                        Text(
                            modelIntegrityOutcomeMessage(ctx, outcome),
                            style = MaterialTheme.typography.bodySmall,
                            color = when {
                                outcome.clean -> MaterialTheme.colorScheme.primary
                                outcome.hasIssues -> MaterialTheme.colorScheme.error
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    }
                }
            }
        }

        // ── 诊断（BO-067：仅本地未捕获异常最小标记，无上传）──
        SettingGroup(stringResource(R.string.settings_group_diagnostics)) {
            Column(
                Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    stringResource(R.string.settings_crash_marker_title),
                    style = MaterialTheme.typography.bodyLarge,
                )
                Text(
                    stringResource(R.string.settings_crash_marker_sub),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                when {
                    !crashMarkerExists -> Text(
                        stringResource(R.string.settings_crash_marker_none),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    crashMarker == null -> Text(
                        stringResource(R.string.settings_crash_marker_unreadable),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    else -> crashMarker?.let { marker ->
                        Text(
                            stringResource(
                                R.string.settings_crash_marker_value,
                                marker.recordedAt,
                                marker.errorCode,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                if (crashMarkerExists) {
                    TextButton(
                        onClick = {
                            if (CrashMarkerStore.clear(crashMarkerFile)) {
                                crashMarker = null
                                crashMarkerExists = false
                                Toast.makeText(
                                    ctx,
                                    ctx.getString(R.string.settings_crash_marker_cleared),
                                    Toast.LENGTH_SHORT,
                                ).show()
                            } else {
                                Toast.makeText(
                                    ctx,
                                    ctx.getString(R.string.settings_crash_marker_clear_failed),
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(stringResource(R.string.settings_crash_marker_clear))
                    }
                }
            }
        }

        // ── 权限状态 ──
        SettingGroup(stringResource(R.string.settings_group_permissions)) {
            SettingRow(
                title = stringResource(R.string.settings_overlay_title),
                sub = stringResource(R.string.settings_overlay_sub),
                status = stringResource(
                    if (overlayOk) R.string.settings_status_granted else R.string.settings_status_not_granted,
                ),
                statusOk = overlayOk,
                onClick = {
                    runCatching {
                        ctx.startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:${ctx.packageName}"),
                            ),
                        )
                    }.onFailure {
                        Log.w(TAG, "open overlay settings failed: code=${LogPrivacy.errorCode(it)}")
                        Toast.makeText(ctx, ctx.getString(R.string.settings_open_settings_failed), Toast.LENGTH_SHORT).show()
                    }
                },
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            SettingRow(
                title = stringResource(R.string.settings_mic_title),
                sub = stringResource(micPermissionSubRes(micState)),
                status = stringResource(micPermissionStatusRes(micState)),
                statusOk = micState == MicPermissionState.GRANTED,
                onClick = {
                    when (micState) {
                        MicPermissionState.GRANTED -> Unit
                        MicPermissionState.DENIED_PERMANENT -> openAppDetails()
                        MicPermissionState.NOT_REQUESTED,
                        MicPermissionState.DENIED_CAN_ASK,
                        -> {
                            MicPermission.markRequested(ctx)
                            micLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        }
                    }
                },
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            SettingRow(
                title = stringResource(R.string.settings_notification_title),
                sub = stringResource(notificationPermissionSubRes(notifState)),
                status = stringResource(notificationPermissionStatusRes(notifState)),
                statusOk = notifState == NotificationPermissionState.GRANTED,
                onClick = {
                    when (notifState) {
                        NotificationPermissionState.GRANTED -> Unit
                        NotificationPermissionState.DENIED_PERMANENT -> openAppDetails()
                        NotificationPermissionState.NOT_REQUESTED,
                        NotificationPermissionState.DENIED_CAN_ASK,
                        -> {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                NotificationPermission.markRequested(ctx)
                                notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            } else {
                                openAppDetails()
                            }
                        }
                    }
                },
            )
        }

        // ── 对话（连续语音对话：2026-10-26 F-16 设置面）──
        SettingGroup(stringResource(R.string.settings_group_conversation)) {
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
                        stringResource(R.string.settings_continuous_title),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    Text(
                        stringResource(R.string.settings_continuous_sub),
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
                            ctx.getString(
                                if (on) R.string.settings_continuous_on else R.string.settings_continuous_off,
                            ),
                            Toast.LENGTH_SHORT,
                        ).show()
                    },
                )
            }
        }

        // ── 识别语言（DEF-20 用户终裁：默认 en + 手动切 zh）──
        SettingGroup(stringResource(R.string.settings_group_asr)) {
            var zhAsr by rememberSaveable { mutableStateOf(Prefs.asrLanguage(ctx) == "zh") }
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.settings_asr_zh_title), style = MaterialTheme.typography.bodyLarge)
                    Text(
                        stringResource(
                            if (zhAsr) R.string.settings_asr_current_zh else R.string.settings_asr_current_en,
                        ),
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
                            ctx.getString(
                                if (on) R.string.settings_asr_switched_zh else R.string.settings_asr_switched_en,
                            ),
                            Toast.LENGTH_SHORT,
                        ).show()
                    },
                )
            }
        }

        if (!isLite) {
            // ── 模型 ──
            SettingGroup(stringResource(R.string.settings_group_model)) {
                SettingRow(
                    title = stringResource(R.string.settings_model_current),
                    sub = modelLabel ?: stringResource(R.string.settings_model_bundled),
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                SettingRow(
                    title = stringResource(R.string.settings_model_use_bundled),
                    sub = stringResource(R.string.settings_model_use_bundled_sub),
                    onClick = {
                        Prefs.setSelectedModelPath(ctx, null)
                        refreshTick++
                        Toast.makeText(ctx, ctx.getString(R.string.settings_model_bundled_restored), Toast.LENGTH_SHORT).show()
                    },
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                SettingRow(
                    title = stringResource(R.string.settings_model_browse),
                    sub = stringResource(R.string.settings_model_browse_sub),
                    onClick = { pickModel.launch(arrayOf("*/*")) },
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                if (models.isEmpty()) {
                    SettingRow(
                        title = stringResource(R.string.settings_model_download_list),
                        sub = stringResource(R.string.settings_model_download_list_empty),
                    )
                } else {
                    for (f in models) {
                        if (f !== models.first()) {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        }
                        SettingRow(
                            title = f.name,
                            sub = stringResource(R.string.settings_model_size_sub, f.length() / 1048576.0),
                            onClick = {
                                Prefs.setSelectedModelPath(ctx, f.absolutePath)
                                refreshTick++
                                Toast.makeText(
                                    ctx,
                                    ctx.getString(R.string.settings_model_selected, f.name),
                                    Toast.LENGTH_SHORT,
                                ).show()
                            },
                        )
                    }
                }
            }

            // ── 推理参数 ──
            SettingGroup(stringResource(R.string.settings_group_inference)) {
                FieldRow(
                    label = stringResource(R.string.settings_nctx),
                    hint = stringResource(R.string.settings_nctx_hint),
                    value = nctxV,
                    keyboardType = KeyboardType.Number,
                ) { nctxV = it }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                FieldRow(
                    label = stringResource(R.string.settings_threads),
                    hint = stringResource(R.string.settings_threads_hint),
                    value = thrV,
                    keyboardType = KeyboardType.Number,
                ) { thrV = it }
            }
        }

        // ── 语音合成（TTS）──
        SettingGroup(stringResource(R.string.settings_group_tts)) {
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
                        Toast.makeText(ctx, ctx.getString(R.string.settings_tts_preview_failed), Toast.LENGTH_SHORT).show()
                    }
                }
            }
            VoiceRow(
                label = stringResource(R.string.settings_voice_zh),
                current = zhSid,
                options = ZH_VOICES,
                previewing = previewing,
                onPick = { zhSid = it; Prefs.setTtsSid(ctx, "zh", it) },
                onPreview = { preview(zhSid, "你好，我是你的桌面宠物。") },
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            VoiceRow(
                label = stringResource(R.string.settings_voice_en),
                current = enSid,
                options = EN_VOICES,
                previewing = previewing,
                onPick = { enSid = it; Prefs.setTtsSid(ctx, "en", it) },
                onPreview = { preview(enSid, "Hello, I am your desktop pet.") },
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            FieldRow(
                label = stringResource(R.string.settings_tts_speed),
                hint = stringResource(R.string.settings_tts_speed_hint),
                value = speedV,
                keyboardType = KeyboardType.Decimal,
            ) { speedV = it }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            FieldRow(
                label = stringResource(R.string.settings_noise_scale),
                hint = stringResource(R.string.settings_noise_scale_hint),
                value = nseV,
                keyboardType = KeyboardType.Decimal,
            ) { nseV = it }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            FieldRow(
                label = stringResource(R.string.settings_noise_scale_w),
                hint = stringResource(R.string.settings_noise_scale_w_hint),
                value = nseWV,
                keyboardType = KeyboardType.Decimal,
            ) { nseWV = it }
        }

        // ── 聊天记录 ──
        SettingGroup(stringResource(R.string.settings_group_history)) {
            SettingRow(
                title = stringResource(R.string.settings_clear_history),
                sub = stringResource(R.string.settings_clear_history_sub),
                onClick = {
                    com.naoacrtoc.app.engine.AppEngines.clearHistory(ctx)
                    Toast.makeText(ctx, ctx.getString(R.string.settings_history_cleared), Toast.LENGTH_SHORT).show()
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
                        ctx.getString(R.string.settings_saved_voice)
                    } else {
                        ctx.getString(R.string.settings_saved_params, Prefs.nCtx(ctx), Prefs.nThreads(ctx))
                    },
                    Toast.LENGTH_SHORT,
                ).show()
            },
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp),
        ) {
            Text(
                stringResource(
                    if (isLite) R.string.settings_save_voice else R.string.settings_save_params,
                ),
                style = MaterialTheme.typography.labelLarge,
            )
        }

        // ── 关于 ──
        SettingGroup(stringResource(R.string.settings_group_about)) {
            SettingRow(
                title = stringResource(R.string.settings_version),
                sub = if (isLite) "${BuildConfig.VERSION_NAME} · Lite" else "${BuildConfig.VERSION_NAME} · Full",
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            SettingRow(
                title = stringResource(R.string.settings_engine),
                sub = stringResource(
                    when {
                        !hasLlmPath -> R.string.settings_engine_lite
                        isLite -> R.string.settings_engine_lite_llm
                        else -> R.string.settings_engine_full
                    },
                ),
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            SettingRow(
                title = stringResource(R.string.settings_privacy),
                sub = stringResource(
                    when {
                        !hasLlmPath -> R.string.settings_privacy_lite
                        isLite -> R.string.settings_privacy_lite_llm
                        else -> R.string.settings_privacy_full
                    },
                ),
            )
        }
    }

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            title = { Text(stringResource(R.string.download_clear_partial_confirm_title)) },
            text = { Text(stringResource(R.string.download_clear_partial_confirm_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showClearConfirm = false
                        val outcome = ModelDownloads.clearPartialDownloads(ctx)
                        Toast.makeText(
                            ctx,
                            clearPartialDownloadResultMessage(ctx, outcome),
                            Toast.LENGTH_SHORT,
                        ).show()
                    },
                ) {
                    Text(stringResource(R.string.download_clear_partial_confirm_action))
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) {
                    Text(stringResource(R.string.download_clear_partial_cancel))
                }
            },
        )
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
    47 to R.string.settings_voice_zh_083,
    3 to R.string.settings_voice_zh_001,
    5 to R.string.settings_voice_zh_003,
    30 to R.string.settings_voice_zh_028,
    58 to R.string.settings_voice_zm_001,
    59 to R.string.settings_voice_zm_002,
)

private val EN_VOICES = listOf(
    0 to R.string.settings_voice_en_maple,
    1 to R.string.settings_voice_en_sol,
    2 to R.string.settings_voice_en_vale,
)

/** 音色行：当前档展示 + 试听 + 下拉选择（选择即生效，无「保存」二次确认） */
@Composable
private fun VoiceRow(
    label: String,
    current: Int,
    options: List<Pair<Int, Int>>,
    previewing: Boolean,
    onPick: (Int) -> Unit,
    onPreview: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val currentName = options.firstOrNull { it.first == current }?.second?.let { stringResource(it) }
        ?: stringResource(R.string.settings_voice_sid, current)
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
                    currentName,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.width(8.dp))
            TextButton(onClick = onPreview, enabled = !previewing) {
                Text(
                    stringResource(
                        if (previewing) R.string.settings_previewing else R.string.settings_preview,
                    ),
                )
            }
            TextButton(onClick = { expanded = true }) { Text(stringResource(R.string.settings_choose)) }
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { (sid, nameRes) ->
                DropdownMenuItem(
                    text = { Text("${stringResource(nameRes)}  (#$sid)") },
                    onClick = {
                        expanded = false
                        onPick(sid)
                    },
                )
            }
        }
    }
}
