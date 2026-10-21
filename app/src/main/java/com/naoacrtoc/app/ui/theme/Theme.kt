package com.naoacrtoc.app.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

/*
 * 全项目**唯一**允许出现色值常量的文件（任务约束：不硬编码颜色/尺寸）。
 * 品牌基准沿用用户拍板的对话视觉：微信语义气泡绿。
 * 字号/字重不另设 Type：直接用 M3 默认 Type Scale（headlineSmall/titleMedium/bodyLarge/
 * bodySmall/labelLarge/labelMedium/labelSmall），需要分级的文案一律走 MaterialTheme.typography。
 * 自定义尺寸集中到 [Dimens]，组件自身的尺寸（导航栏高度、点击目标 ≥48dp 等）交给 M3 组件规范。
 */

// ================= 色值常量（仅此一文件允许） =================

private val DarkColors = darkColorScheme(
    primary = Color(0xFF9CD67C),
    onPrimary = Color(0xFF0C3203),
    primaryContainer = Color(0xFF224A16),
    onPrimaryContainer = Color(0xFFB7F1A0),
    secondary = Color(0xFFBACCB6),
    onSecondary = Color(0xFF253425),
    secondaryContainer = Color(0xFF3B4B3A),
    onSecondaryContainer = Color(0xFFD5E4D0),
    tertiary = Color(0xFFA8CFE0),
    onTertiary = Color(0xFF0F3441),
    tertiaryContainer = Color(0xFF2E4B58),
    onTertiaryContainer = Color(0xFFC2E9F9),
    error = Color(0xFFFCB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A),
    onErrorContainer = Color(0xFFFFDAD6),
    background = Color(0xFF111411),
    onBackground = Color(0xFFE1E3DE),
    surface = Color(0xFF111411),
    onSurface = Color(0xFFE1E3DE),
    surfaceVariant = Color(0xFF414940),
    onSurfaceVariant = Color(0xFFC1C9BD),
    outline = Color(0xFF8B9388),
    outlineVariant = Color(0xFF414940),
    surfaceContainer = Color(0xFF191C19),
    surfaceContainerHigh = Color(0xFF242823),
)

private val LightColors = lightColorScheme(
    primary = Color(0xFF3F6A28),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFBFF19C),
    onPrimaryContainer = Color(0xFF0B3200),
    secondary = Color(0xFF52634F),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFD5E8CF),
    onSecondaryContainer = Color(0xFF111F10),
    tertiary = Color(0xFF38656A),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFBCEBF1),
    onTertiaryContainer = Color(0xFF002023),
    error = Color(0xFFBA1A1A),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002),
    background = Color(0xFFF9FAF3),
    onBackground = Color(0xFF1A1C18),
    surface = Color(0xFFF9FAF3),
    onSurface = Color(0xFF1A1C18),
    surfaceVariant = Color(0xFFE0E4D8),
    onSurfaceVariant = Color(0xFF44483F),
    outline = Color(0xFF74796F),
    outlineVariant = Color(0xFFC4C8BC),
    surfaceContainer = Color(0xFFF0F2EA),
    surfaceContainerHigh = Color(0xFFEAEDE4),
)

// ================= 会话语义色（M3 角色之外的最小扩展，避免散落硬编码） =================

/** 用户/宠物气泡专色。宠物气泡底直接用 colorScheme.surfaceContainerHigh（M3 角色，无常量）。 */
data class ChatColors(val bubbleUser: Color, val onBubbleUser: Color)

val LocalChatColors = staticCompositionLocalOf {
    ChatColors(bubbleUser = Color(0xFF95EC69), onBubbleUser = Color(0xFF0B3D00))
}

/** 取会话语义色（气泡等） */
@Composable
fun chatColors(): ChatColors = LocalChatColors.current

// ================= 尺寸集中地（组件规范覆盖不到的自定义尺寸） =================

object Dimens {
    val avatar = 36.dp
    val bubbleMaxWidth = 300.dp
    val bubbleCorner = 16.dp
    val bubbleTail = 4.dp
    /** 输入框最大高度：4 行封顶后内部滚动 */
    val inputMaxHeight = 120.dp
}

// ================= 主题入口 =================

/**
 * 应用主题：跟随系统深浅色；API31+ 自动尝试动态取色（本机 API29 走上面的手调双色板）。
 * 气泡语义色**不**随动态色变化（对话视觉是品牌识别，锁定品牌绿）。
 */
@Composable
fun NaoacrtocTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val colorScheme: ColorScheme = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        darkTheme -> DarkColors
        else -> LightColors
    }
    CompositionLocalProvider(
        LocalChatColors provides if (darkTheme) {
            ChatColors(bubbleUser = Color(0xFF2E6B22), onBubbleUser = Color(0xFFE3F5D9))
        } else {
            ChatColors(bubbleUser = Color(0xFF95EC69), onBubbleUser = Color(0xFF0B3D00))
        },
    ) {
        MaterialTheme(colorScheme = colorScheme, content = content)
    }
}
