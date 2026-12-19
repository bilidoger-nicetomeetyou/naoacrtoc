package com.naoacrtoc.app.ui.main

import android.util.Log
import com.naoacrtoc.core.util.LogPrivacy
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.naoacrtoc.app.R
import com.naoacrtoc.app.conversation.ChatArchive
import com.naoacrtoc.app.conversation.ChatEntry
import com.naoacrtoc.app.engine.AppEngines
import com.naoacrtoc.app.ui.theme.Dimens
import com.naoacrtoc.app.ui.theme.chatColors
import com.naoacrtoc.core.pipeline.Turn
import com.naoacrtoc.core.pipeline.PetState
import com.naoacrtoc.core.router.AppRouter
import com.naoacrtoc.core.router.RouterEvent
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private const val TAG = "ChatPage"

/**
 * 对话页（微信式气泡；R-UI-6/7/8 的 Compose M3 重写）。
 *
 * 数据源 = 引擎 [AppEngines.engine()] 的 chatLog（1s 轮询，引擎无 Flow）。
 * 发送状态三态（乐观气泡）：等待引擎就绪（预载期发送→就绪自动发出）→
 * 发送中→引擎入账转正；真实忙（录音/思考/说话中）→ 失败红字，点击重试。
 */
@Composable
fun ChatScreen() {
    val ctx = LocalContext.current
    val focusManager = LocalFocusManager.current
    val archiveTitle = stringResource(R.string.archive_title)
    val archiveExportedAt = stringResource(R.string.archive_exported_at)
    val archiveMe = stringResource(R.string.archive_me)
    val archivePet = stringResource(R.string.archive_pet)
    var text by rememberSaveable { mutableStateOf("") }
    var entries by remember { mutableStateOf<List<ChatEntry>>(emptyList()) }
    var pendingText by rememberSaveable { mutableStateOf<String?>(null) }
    /** 乐观条目三态：1=等待引擎就绪（预载期发送→就绪自动发出） 2=已受理待入账 3=失败可重试 */
    var pendingState by rememberSaveable { mutableIntStateOf(0) }
    var inputFocused by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val timeFmt = remember { SimpleDateFormat("HH:mm", Locale.getDefault()) }
    val scope = rememberCoroutineScope()
    val pipelineSt by AppEngines.pipeline.collectAsState()
    var engineReady by remember { mutableStateOf(true) }
    var pendingLegacyArchive by remember { mutableStateOf<Pair<String, String>?>(null) }
    val legacySaveLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain"),
    ) { uri ->
        val pending = pendingLegacyArchive
        pendingLegacyArchive = null
        if (uri != null && pending != null) {
            runCatching { ChatArchive.writeText(ctx, uri, pending.second) }
                .onSuccess {
                    Toast.makeText(ctx, R.string.chat_saved_picked, Toast.LENGTH_SHORT).show()
                }
                .onFailure {
                    Log.w(TAG, "save chat archive failed: code=${LogPrivacy.errorCode(it)}")
                    Toast.makeText(ctx, R.string.chat_save_failed, Toast.LENGTH_SHORT).show()
                }
        }
    }

    LaunchedEffect(Unit) {
        while (isActive) {
            val eng = AppEngines.engine()
            engineReady = eng != null
            val snap = eng?.chatSnapshot().orEmpty()
            entries = snap
            if (pendingText != null && pendingState == 2) {
                // 引擎已入账真实用户气泡 → 撤掉乐观条目（发完即「已发」）
                if (snap.any { it.role == Turn.Role.USER && it.text == pendingText }) {
                    pendingText = null
                    pendingState = 0
                }
            }
            delay(1000)
        }
    }

    fun submit(raw: String) {
        val t = raw.trim()
        if (t.isEmpty()) return
        val eng = AppEngines.engine()
        if (eng == null || AppEngines.preloadActive()) {
            // 引擎未就绪（应用冷启预载 ~18s）：**不是失败**——转排队等待态，
            // 宿主就绪后自动发出（随应用启动体验的收尾：聊天等引擎，不让用户
            // 感知加载窗）。真实机缺陷：曾于此窗口直接判失败+误导性「宠物正忙」。
            pendingText = t
            pendingState = 1
            scope.launch {
                while (AppEngines.engine() == null || AppEngines.preloadActive()) {
                    delay(500)
                }
                val eng = AppEngines.engine()
                // D-ROUTE-03：唯一通道 publish。busy 前判保原「受理失败」回执
                // 语义（sayText 内 guard 同构）；eng 就绪 ⟹ 订阅已在；isBusy 是读面
                val isFree = eng != null && !eng.isBusy()
                if (isFree) AppRouter.publish(RouterEvent.RequestTextSession(t))
                val ok = isFree
                if (pendingText == t && pendingState == 1) { // 用户没动它（没重试/没删）
                    pendingState = if (ok) 2 else 3
                    if (!ok) {
                        Toast.makeText(ctx, R.string.chat_engine_accept_failed, Toast.LENGTH_SHORT).show()
                    }
                }
            }
            return
        }
        val ok = !eng.isBusy()
        if (ok) AppRouter.publish(RouterEvent.RequestTextSession(t))
        pendingText = t
        pendingState = if (ok) 2 else 3
        if (!ok) {
            Toast
                .makeText(ctx, R.string.chat_busy_try_later, Toast.LENGTH_SHORT)
                .show()
        }
    }

    fun sendFromField() {
        val t = text
        if (t.isBlank()) return
        text = "" // 发送后清空输入，键盘保持（不强制收起）
        submit(t)
    }

    val displayCount = entries.size + (if (pendingText != null) 1 else 0)

    Column(Modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                // 点列表任意处收起键盘（API29 下 BACK 收键盘后焦点残留的兜底）
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) { focusManager.clearFocus(force = true) },
            contentPadding = PaddingValues(vertical = 8.dp),
        ) {
            itemsIndexed(entries) { idx, e ->
                // key 采用默认 index（局部追加序）——**禁用业务 key**：ts 同毫秒
                // （user turn/回答/音频条目可同毫秒入账）曾致 LazyColumn
                // IllegalArgumentException FATAL（用户实测 13:19）；index 与引擎
                // chatLog 序一致，replayChatAudio(idx) 语义自洽
                BubbleRow(e, idx, timeFmt)
            }
            pendingText?.let { p ->
                item {
                    PendingRow(
                        text = p,
                        state = pendingState,
                        time = timeFmt.format(Date()),
                        onRetry = { if (pendingState == 3) submit(p) },
                    )
                }
            }
        }

        // 就绪状态条（用户要求：模型/声音未就绪需明确告知 + 相应逻辑）
        when {
            !engineReady && pipelineSt == PetState.LOADING ->
                Text(
                    stringResource(R.string.chat_engine_loading_queue),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            !engineReady ->
                Text(
                    stringResource(R.string.chat_engine_not_ready),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
        }

        // 低强调保存入口（聊天的导出能力，全量 chatLog）
        TextButton(
            onClick = {
                val snap = AppEngines.engine()?.chatSnapshot().orEmpty()
                if (snap.isEmpty()) {
                    Toast.makeText(ctx, R.string.chat_no_history, Toast.LENGTH_SHORT).show()
                    return@TextButton
                }
                val name = "chat_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".txt"
                val archive = ChatArchive.render(
                    snap.map { Turn(it.role, it.text) },
                    title = archiveTitle,
                    exportedAtPrefix = archiveExportedAt,
                    userLabel = archiveMe,
                    petLabel = archivePet,
                )
                if (ChatArchive.usesSystemPicker()) {
                    pendingLegacyArchive = name to archive
                    runCatching { legacySaveLauncher.launch(name) }
                        .onFailure {
                            pendingLegacyArchive = null
                            Log.w(TAG, "save chat archive failed: code=${LogPrivacy.errorCode(it)}")
                            Toast.makeText(ctx, R.string.chat_save_failed, Toast.LENGTH_SHORT).show()
                        }
                } else {
                    runCatching { ChatArchive.saveText(ctx, name, archive) }
                        .onSuccess {
                            Toast.makeText(ctx, ctx.getString(R.string.chat_saved, it), Toast.LENGTH_SHORT).show()
                        }
                        .onFailure {
                            Log.w(TAG, "save chat archive failed: code=${LogPrivacy.errorCode(it)}")
                            Toast.makeText(ctx, R.string.chat_save_failed, Toast.LENGTH_SHORT).show()
                        }
                }
            },
            modifier = Modifier.align(Alignment.End),
        ) {
            Text(stringResource(R.string.chat_save_history), style = MaterialTheme.typography.labelLarge)
        }

        // 输入行：语音（引擎点击说话链路，VAD 自动判完）| 多行输入（4 行封顶内滚）| 发送
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            FilledTonalButton(
                onClick = {
                    val engine = AppEngines.engine()
                    when {
                        engine == null ->
                            Toast.makeText(ctx, R.string.chat_engine_preloading, Toast.LENGTH_SHORT).show()
                        engine.isBusy() ->
                            Toast.makeText(ctx, R.string.chat_pet_busy, Toast.LENGTH_SHORT).show()
                        else -> {
                            engine.startListening()
                            Toast.makeText(ctx, R.string.chat_listening_hint, Toast.LENGTH_SHORT).show()
                        }
                    }
                },
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(stringResource(R.string.chat_voice), style = MaterialTheme.typography.labelLarge)
            }
            Spacer(Modifier.size(8.dp))
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                modifier = Modifier
                    .weight(1f)
                    .heightIn(max = Dimens.inputMaxHeight)
                    .onFocusChanged { inputFocused = it.isFocused },
                placeholder = { Text(stringResource(R.string.chat_input_placeholder), style = MaterialTheme.typography.bodyLarge) },
                shape = RoundedCornerShape(20.dp),
                maxLines = 4,
                textStyle = MaterialTheme.typography.bodyLarge.copy(
                    color = MaterialTheme.colorScheme.onSurface,
                ),
                colors = OutlinedTextFieldDefaults.colors(),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { sendFromField() }),
            )
            Spacer(Modifier.size(8.dp))
            FilledIconButton(
                onClick = { sendFromField() },
                enabled = text.isNotBlank(), // 空输入禁用发送
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Icon(Icons.AutoMirrored.Filled.Send, contentDescription = stringResource(R.string.chat_send))
            }
        }
    }

    // 键盘弹起 / 消息变化 → 滚到底保持最后一条可见
    LaunchedEffect(displayCount, inputFocused) {
        if (displayCount > 0) {
            listState.animateScrollToItem(displayCount - 1)
        }
    }
}

/** 单条消息：头像 + 气泡（含 ▶ 语音条）+ 时间戳。用户在右侧绿泡，宠物在左侧灰泡。 */
@Composable
private fun BubbleRow(e: ChatEntry, idx: Int, timeFmt: SimpleDateFormat) {
    val user = e.role == Turn.Role.USER
    val colors = chatColors()
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp),
        horizontalArrangement = if (user) Arrangement.End else Arrangement.Start,
        verticalAlignment = Alignment.Top,
    ) {
        if (!user) Avatar(pet = true)
        Column(
            Modifier
                .widthIn(max = Dimens.bubbleMaxWidth)
                .padding(horizontal = 6.dp),
        ) {
            Surface(
                color = if (user) colors.bubbleUser else MaterialTheme.colorScheme.surfaceContainerHigh,
                // 微信语义：靠近头像一侧收小角
                shape = RoundedCornerShape(
                    topStart = if (user) Dimens.bubbleCorner else Dimens.bubbleTail,
                    topEnd = if (user) Dimens.bubbleTail else Dimens.bubbleCorner,
                    bottomStart = Dimens.bubbleCorner,
                    bottomEnd = Dimens.bubbleCorner,
                ),
            ) {
                Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                    Text(
                        e.text.trim(),
                        style = MaterialTheme.typography.bodyLarge,
                        color = if (user) colors.onBubbleUser else MaterialTheme.colorScheme.onSurface,
                    )
                    // ▶ 语音条：当轮内存音频（audio）或持久化音频（audioFile——DEF-8④
                    // 重启恢复条目）任一存在即显示；恢复条目时长未知 → 标签「语音」
                    // （点击时 lazy 解码，时长由引擎「聊天回放」日志留证）
                    if (e.audio != null || e.audioFile != null) {
                        Row(
                            Modifier
                                .heightIn(min = 40.dp)
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                ) {
                                    // 忙时引擎拒绝（返回 false）→ 由引擎侧 toast 提示
                                    AppEngines.engine()?.replayChatAudio(idx)
                                }
                                .padding(top = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                Icons.Filled.PlayArrow,
                                contentDescription = stringResource(R.string.chat_play_voice),
                                tint = if (user) colors.onBubbleUser else MaterialTheme.colorScheme.primary,
                            )
                            Spacer(Modifier.size(4.dp))
                            Text(
                                e.audio?.let { audio ->
                                    stringResource(R.string.chat_voice_seconds, audio.size / e.sr.toFloat())
                                } ?: stringResource(R.string.chat_voice_label),
                                style = MaterialTheme.typography.labelMedium,
                                color = if (user) colors.onBubbleUser else MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }
            }
            Text(
                timeFmt.format(Date(e.ts)),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .padding(top = 2.dp)
                    .align(if (user) Alignment.End else Alignment.Start),
            )
        }
        if (user) Avatar(pet = false)
    }
}

/** 乐观发送条目：等待引擎就绪 / 发送中 / 失败（点击重试）。 */
@Composable
private fun PendingRow(text: String, state: Int, time: String, onRetry: () -> Unit) {
    val colors = chatColors()
    // 1=等待引擎就绪（中性） 2=发送中（品牌绿） 3=失败（错误底）
    val bubbleColor = when (state) {
        3 -> MaterialTheme.colorScheme.errorContainer
        1 -> MaterialTheme.colorScheme.surfaceContainerHigh
        else -> colors.bubbleUser
    }
    val textColor = when (state) {
        3 -> MaterialTheme.colorScheme.onErrorContainer
        1 -> MaterialTheme.colorScheme.onSurface
        else -> colors.onBubbleUser
    }
    val caption = when (state) {
        1 -> stringResource(R.string.chat_waiting_engine)
        3 -> stringResource(R.string.chat_send_failed_retry, time)
        else -> stringResource(R.string.chat_sending, time)
    }
    val captionColor = if (state == 3) {
        MaterialTheme.colorScheme.error
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.End,
        verticalAlignment = Alignment.Top,
    ) {
        Column(
            Modifier
                .widthIn(max = Dimens.bubbleMaxWidth)
                .padding(horizontal = 6.dp),
        ) {
            Surface(
                color = bubbleColor,
                shape = RoundedCornerShape(
                    topStart = Dimens.bubbleCorner,
                    topEnd = Dimens.bubbleTail,
                    bottomStart = Dimens.bubbleCorner,
                    bottomEnd = Dimens.bubbleCorner,
                ),
            ) {
                Text(
                    text,
                    style = MaterialTheme.typography.bodyLarge,
                    color = textColor,
                    modifier = Modifier
                        .padding(horizontal = 12.dp, vertical = 8.dp)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            enabled = state == 3,
                            onClick = onRetry,
                        ),
                )
            }
            Text(
                caption,
                style = MaterialTheme.typography.labelSmall,
                color = captionColor,
                modifier = Modifier
                    .padding(top = 2.dp)
                    .align(Alignment.End),
            )
        }
    }
}

/** 圆形头像：宠物 = primaryContainer + Face；用户 = secondaryContainer + Person */
@Composable
private fun Avatar(pet: Boolean) {
    Box(
        Modifier
            .size(Dimens.avatar)
            .clip(CircleShape)
            .background(
                if (pet) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    MaterialTheme.colorScheme.secondaryContainer
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            if (pet) Icons.Filled.Face else Icons.Filled.Person,
            contentDescription = null,
            tint = if (pet) {
                MaterialTheme.colorScheme.onPrimaryContainer
            } else {
                MaterialTheme.colorScheme.onSecondaryContainer
            },
        )
    }
}
