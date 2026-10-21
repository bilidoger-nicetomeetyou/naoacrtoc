package com.naoacrtoc.app.ui.main

import android.content.Intent
import android.provider.Settings
import android.widget.Toast
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.naoacrtoc.app.pet.PetService

/**
 * 主界面（Compose M3 重写，用户拍板三项：全 Compose / 双页签 / 跟随系统双色板）。
 *
 * 结构：
 * ```
 * Scaffold(.imePadding)                       ← edge-to-edge；API31+ 用 ime inset，API29 靠 adjustResize
 * ├─ bottomBar: NavigationBar（对话 | 设置）    ← 键盘弹起时整条隐藏（AnimatedVisibility）
 * └─ content: 标题行（含右上角宠物开关）
 *            + AnimatedContent(对话页 | 设置页)  ← 页内状态经 rememberSaveable 存活
 * ```
 * 页面切换状态保持：对话输入框文字 / 滚动位（rememberLazyListState）/ 设置页参数框
 * 全部走 rememberSaveable，切页（ AnimatedContent 会摘除组合）后恢复。
 */
@Composable
fun MainScreen() {
    val ctx = LocalContext.current
    var page by rememberSaveable { mutableIntStateOf(0) } // 0=对话 1=设置
    var inputFocused by rememberSaveable { mutableStateOf(false) }

    var petRunning by remember { mutableStateOf(PetService.isRunning.value) }
    LaunchedEffect(Unit) {
        while (true) {
            petRunning = PetService.isRunning.value
            kotlinx.coroutines.delay(500)
        }
    }

    // 键盘可见性：API30+ 用真实 ime inset；API29（本机）无 ime inset（恒 0），
    // 以「输入框聚焦」为代理信号。妥协点：BACK 收起键盘后焦点可残留 → 底部栏保持隐藏，
    // 点一下列表即失焦恢复（ChatScreen 已在列表上挂 clearFocus）。窗口本身由
    // adjustResize 保证输入框不被遮挡 —— 不用固定 padding 估算键盘高度。
    val imeVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    val typing = imeVisible || inputFocused

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .imePadding(),
        bottomBar = {
            AnimatedVisibility(
                visible = !typing,
                enter = slideInVertically { it } + fadeIn(),
                exit = slideOutVertically { it } + fadeOut(),
            ) {
                NavigationBar {
                    NavigationBarItem(
                        selected = page == 0,
                        onClick = { page = 0 },
                        icon = { Icon(Icons.Filled.Face, contentDescription = null) },
                        label = { Text("对话") },
                    )
                    // 用户拍板：设置固定最右侧，纯齿轮，无文字
                    NavigationBarItem(
                        selected = page == 1,
                        onClick = { page = 1 },
                        icon = { Icon(Icons.Filled.Settings, contentDescription = "设置") },
                        label = null,
                    )
                }
            }
        },
    ) { inner ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(inner),
        ) {
            // 标题行（R-UI-3 单行标题）+ 宠物开关（用户拍板：右上角，R-UI-1/2）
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
                                    .makeText(ctx, "先在 设置 页签授予悬浮窗权限", Toast.LENGTH_SHORT)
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
                        if (petRunning) "关闭宠物" else "开启宠物",
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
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
                    0 -> ChatScreen(onInputFocus = { inputFocused = it })
                    else -> SettingsScreen(onInputFocus = { inputFocused = it })
                }
            }
        }
    }
}
