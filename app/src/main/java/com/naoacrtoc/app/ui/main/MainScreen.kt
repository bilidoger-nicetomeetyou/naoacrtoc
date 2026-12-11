package com.naoacrtoc.app.ui.main

import android.content.Intent
import android.provider.Settings
import android.widget.Toast
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.naoacrtoc.app.R
import com.naoacrtoc.app.engine.AppEngines
import com.naoacrtoc.app.pet.PetService
import com.naoacrtoc.app.speech.ModelInstaller
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 主界面（第二轮拍板：**标签栏移顶部**，两页签均纯图标——「对话」图标无文字，
 * 「设置」齿轮最右）。
 *
 * 结构：
 * ```
 * Scaffold(.imePadding)                 ← API31+ 真 ime inset；API29 靠 adjustResize 窗口缩放
 * └─ Column(padding(inner))             ← inner 含 状态栏/导航栏 inset
 *    ├─ 标题行（naoacrtoc + 右上角宠物开关）
 *    ├─ TabRow（对话=图标 | 设置=齿轮，均无文字；高 48dp）
 *    └─ AnimatedContent(对话页 | 设置页)  ← 页内状态 rememberSaveable 存续
 * ```
 *
 * 用户实测缺陷的根因修复：旧版标签栏在底部且随键盘隐藏（焦点代理信号在
 * API29 BACK 收键盘后失真→不恢复）。移顶后标签栏与 IME **无重叠**，
 * 不再有任何隐藏逻辑——键盘收起后它永远在。
 */
@Composable
fun MainScreen() {
    val ctx = LocalContext.current
    var page by rememberSaveable { mutableIntStateOf(0) } // 0=对话 1=设置

    // ADR-022：正常发布包不带权重，首启先下载 base 包（ASR+TTS）。
    // 旧版内置模型升级时 installIfNeeded 会重建清单，不会重复下载。
    var modelsReady by remember { mutableStateOf(ModelInstaller.isComplete(ctx)) }
    LaunchedEffect(Unit) {
        if (!modelsReady) {
            modelsReady = withContext(Dispatchers.IO) {
                ModelInstaller.installIfNeeded(ctx) || ModelInstaller.isComplete(ctx)
            }
        }
    }
    if (!modelsReady) {
        ModelSetupScreen(
            onInstalled = {
                modelsReady = true
                AppEngines.startPreload(ctx)
            },
        )
        return
    }

    var petRunning by remember { mutableStateOf(PetService.isRunning.value) }
    LaunchedEffect(Unit) {
        while (true) {
            petRunning = PetService.isRunning.value
            kotlinx.coroutines.delay(500)
        }
    }

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .imePadding(),
    ) { inner ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(inner),
        ) {
            // 标题行 + 宠物开关（用户前轮拍板：右上角；停止服务不再释放引擎）
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("naoacrtoc", style = MaterialTheme.typography.headlineSmall)
                FilledTonalButton(
                    onClick = {
                        when {
                            petRunning ->
                                ctx.stopService(Intent(ctx, PetService::class.java))
                            !Settings.canDrawOverlays(ctx) -> {
                                Toast
                                    .makeText(ctx, ctx.getString(R.string.main_overlay_required), Toast.LENGTH_SHORT)
                                    .show()
                                page = 1
                            }
                            else ->
                                ctx.startService(Intent(ctx, PetService::class.java))
                        }
                    },
                    contentPadding = PaddingValues(horizontal = 14.dp),
                ) {
                    Text(
                        stringResource(if (petRunning) R.string.main_close_pet else R.string.main_open_pet),
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }

            // 顶部标签栏：M3 TabRow，两页签 icon-only（icon-only= 48dp，M3 规范自带）
            TabRow(
                selectedTabIndex = page,
                containerColor = MaterialTheme.colorScheme.surface,
            ) {
                Tab(
                    selected = page == 0,
                    onClick = { page = 0 },
                    icon = { Icon(Icons.Filled.Face, contentDescription = stringResource(R.string.tab_chat)) },
                )
                // 设置固定最右（前轮拍板沿用）
                Tab(
                    selected = page == 1,
                    onClick = { page = 1 },
                    icon = { Icon(Icons.Filled.Settings, contentDescription = stringResource(R.string.tab_settings)) },
                )
            }

            AnimatedContent(
                targetState = page,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(140)) },
                label = "mainTabs",
            ) { p ->
                when (p) {
                    0 -> ChatScreen()
                    else -> SettingsScreen()
                }
            }
        }
    }
}
