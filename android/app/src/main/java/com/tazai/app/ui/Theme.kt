package com.tazai.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import java.util.Calendar

/** 暖纸手账语言：暖纸底、墨字、暖陶点缀；微信绿只给发送与自己的气泡。 */
object Palette {
    val Paper = Color(0xFFF7F1E6)
    val Card = Color(0xFFFFFDF8)
    val Ink = Color(0xFF2B2620)
    val Muted = Color(0xFF8A7D6B)
    val Accent = Color(0xFFC47A4A)
    val AccentSoft = Color(0xFFF3E2D3)
    val Line = Color(0xFFE8DCC8)
    // 输入框（界面优化批）：纯白底与暖纸背景拉开，茶色边框看得清哪里能填。
    val FieldBg = Color.White
    val FieldBorder = Color(0xFFC9AE8C)
    val WeChatGreen = Color(0xFF07C160)
    val OwnBubble = Color(0xFFD9EAD3)
    val TheaterBg = Color(0xFF241D16)
    val TheaterCard = Color(0xFF33291E)
    val TheaterText = Color(0xFFF3E9D8)
    val Danger = Color(0xFFB3261E)
}

// 0.0.20 弹窗主题统一：色板补全所有 surface 层级，
// 不让 Material 默认淡紫色从弹窗/菜单里漏出来。
private val scheme = lightColorScheme(
    primary = Palette.Accent,
    onPrimary = Color.White,
    primaryContainer = Palette.AccentSoft,
    onPrimaryContainer = Palette.Ink,
    secondary = Palette.Accent,
    onSecondary = Color.White,
    secondaryContainer = Palette.AccentSoft,
    onSecondaryContainer = Palette.Ink,
    tertiary = Palette.Muted,
    onTertiary = Color.White,
    tertiaryContainer = Palette.AccentSoft,
    onTertiaryContainer = Palette.Ink,
    background = Palette.Paper,
    onBackground = Palette.Ink,
    surface = Palette.Card,
    onSurface = Palette.Ink,
    surfaceVariant = Palette.AccentSoft,
    onSurfaceVariant = Palette.Muted,
    surfaceTint = Palette.Card,
    surfaceBright = Palette.Card,
    surfaceDim = Palette.Paper,
    surfaceContainerLowest = Palette.Card,
    surfaceContainerLow = Palette.Card,
    surfaceContainer = Palette.Card,
    surfaceContainerHigh = Palette.Card,
    surfaceContainerHighest = Palette.AccentSoft,
    inverseSurface = Palette.Ink,
    inverseOnSurface = Palette.Paper,
    inversePrimary = Palette.AccentSoft,
    outline = Palette.Line,
    outlineVariant = Palette.Line,
    scrim = Color(0xFF2B2018),
    error = Palette.Danger,
    onError = Color.White,
    errorContainer = Color(0xFFF6E3DE),
    onErrorContainer = Palette.Danger,
)

private val typography = Typography(
    headlineMedium = TextStyle(
        fontFamily = FontFamily.Serif, fontWeight = FontWeight.SemiBold, fontSize = 26.sp,
    ),
    titleLarge = TextStyle(
        fontFamily = FontFamily.Serif, fontWeight = FontWeight.SemiBold, fontSize = 21.sp,
    ),
    titleMedium = TextStyle(fontWeight = FontWeight.SemiBold, fontSize = 17.sp),
    bodyLarge = TextStyle(fontSize = 16.sp, lineHeight = 24.sp),
    bodyMedium = TextStyle(fontSize = 15.sp, lineHeight = 22.sp),
    bodySmall = TextStyle(fontSize = 13.sp, lineHeight = 19.sp),
    labelMedium = TextStyle(fontSize = 13.sp, fontWeight = FontWeight.Medium),
)

@Composable
fun TazaiTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = scheme, typography = typography, content = content)
}

/** 时段色调：清晨/白天/黄昏/夜晚四档背景渐变。 */
@Composable
fun TimeBackdrop(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
    val colors = when (hour) {
        in 5..8 -> listOf(Color(0xFFFBEEDD), Color(0xFFF7F1E6))
        in 9..16 -> listOf(Color(0xFFF9F3E8), Color(0xFFF7F1E6))
        in 17..19 -> listOf(Color(0xFFF6E3CE), Color(0xFFF3E7D8))
        else -> listOf(Color(0xFFEFE6D8), Color(0xFFE9DFCE))
    }
    Box(
        modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(colors))
    ) { content() }
}
