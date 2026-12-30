package com.tazai.app.ui

import android.util.Base64
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tazai.app.data.Api
import com.tazai.app.data.ThemeSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Calendar

/** 暖纸手账语言：暖纸底、墨字、暖陶点缀；微信绿只给发送与自己的气泡。 */
object Palette {
    // 0.1.13 界面批：全局外观（暖纸/深茶墨）可切换，状态驱动全页重组；
    // 剧场内暖纸按钮仍是本场临时切换，不受此影响。
    // 0.1.15：主题包在此之上覆盖颜色/字体/圆角/气泡/背景图；
    // 无主题（或主题被卸）时回到暖纸/深茶墨原样。
    var isDark by mutableStateOf(false)
    var Paper by mutableStateOf(Color(0xFFF7F1E6))
    var Card by mutableStateOf(Color(0xFFFFFDF8))
    var Ink by mutableStateOf(Color(0xFF2B2620))
    var Muted by mutableStateOf(Color(0xFF8A7D6B))
    var Accent by mutableStateOf(Color(0xFFC47A4A))
    var AccentSoft by mutableStateOf(Color(0xFFF3E2D3))
    var Line by mutableStateOf(Color(0xFFE8DCC8))
    var FieldBg by mutableStateOf(Color.White)
    var FieldBorder by mutableStateOf(Color(0xFFC9AE8C))
    var OwnBubble by mutableStateOf(Color(0xFFD9EAD3))
    var OtherBubble by mutableStateOf(Color(0xFFFFFDF8))
    /** 卡片圆角 dp（主题 corner_radius，默认 18）。 */
    var cornerRadius by mutableStateOf(18)
    /** 气泡圆角 dp 与形状（round/square/tail，默认现有 tail 18）。 */
    var bubbleRadius by mutableStateOf(18)
    var bubbleStyle by mutableStateOf("tail")
    /** 主题字体名（serif/sans/mono/cursive），空 = 默认。 */
    var fontName by mutableStateOf("")
    /** 主题背景图（本机路径 / data: URI / 插件附件相对路径），空 = 时段渐变。 */
    var backgroundImage by mutableStateOf("")
    /** 背景图所属插件 id：相对路径按这个插件的附件解析，空 = 无插件来源。 */
    var backgroundPluginId by mutableStateOf("")
    /** 当前生效主题键（插件id/主题id），空 = 暖纸/深茶墨。 */
    var activeThemeKey by mutableStateOf("")
    var activeThemeName by mutableStateOf("")
    /** 外观字号档：0 小 / 1 标准 / 2 大 / 3 特大（全局 fontScale 倍率）。 */
    var fontScaleLevel by mutableStateOf(1)

    val fontScaleFactor: Float
        get() = when (fontScaleLevel) {
            0 -> 0.9f
            2 -> 1.12f
            3 -> 1.25f
            else -> 1.0f
        }

    fun applyAppearance(dark: Boolean) {
        isDark = dark
        activeThemeKey = ""
        activeThemeName = ""
        cornerRadius = 18
        bubbleRadius = 18
        bubbleStyle = "tail"
        fontName = ""
        backgroundImage = ""
        backgroundPluginId = ""
        if (dark) {
            Paper = Color(0xFF211A13); Card = Color(0xFF2B2219); Ink = Color(0xFFEFE4D2)
            Muted = Color(0xFFB8A68E); Accent = Color(0xFFD08A56); AccentSoft = Color(0xFF3D2E20)
            Line = Color(0xFF4A3A2A); FieldBg = Color(0xFF33291E); FieldBorder = Color(0xFF6B543C)
            OwnBubble = Color(0xFF3E5A3A); OtherBubble = Color(0xFF2B2219)
        } else {
            Paper = Color(0xFFF7F1E6); Card = Color(0xFFFFFDF8); Ink = Color(0xFF2B2620)
            Muted = Color(0xFF8A7D6B); Accent = Color(0xFFC47A4A); AccentSoft = Color(0xFFF3E2D3)
            Line = Color(0xFFE8DCC8); FieldBg = Color.White; FieldBorder = Color(0xFFC9AE8C)
            OwnBubble = Color(0xFFD9EAD3); OtherBubble = Color(0xFFFFFDF8)
        }
    }

    /**
     * 应用一个主题包主题：五色映射到色板，缺的色按底色派生，
     * 绝不因主题少写一个字段就把界面刷成透明/黑。
     */
    fun applyTheme(spec: ThemeSpec) {
        val bg = parseHexColor(spec.background) ?: Color(0xFFF7F1E6)
        val surface = parseHexColor(spec.surface) ?: blend(bg, Color.White, 0.55f)
        val text = parseHexColor(spec.text)
            ?: if (luminance(bg) < 0.35f) Color(0xFFF3E9D8) else Color(0xFF2B2620)
        val primary = parseHexColor(spec.primary) ?: Color(0xFFC47A4A)
        val muted = parseHexColor(spec.muted) ?: blend(text, bg, 0.45f)
        isDark = luminance(bg) < 0.35f
        Paper = bg
        Card = surface
        Ink = text
        Muted = muted
        Accent = primary
        AccentSoft = blend(primary, bg, 0.82f)
        Line = blend(text, bg, 0.86f)
        FieldBg = surface
        FieldBorder = blend(primary, bg, 0.55f)
        OwnBubble = parseHexColor(spec.bubbleOwnColor) ?: blend(primary, bg, 0.72f)
        OtherBubble = parseHexColor(spec.bubbleOtherColor) ?: surface
        cornerRadius = spec.cornerRadius ?: 18
        bubbleStyle = when (spec.bubbleStyle.trim().lowercase()) {
            "round", "rounded", "圆", "圆角" -> "round"
            "square", "sharp", "方", "直角" -> "square"
            else -> "tail"
        }
        bubbleRadius = spec.bubbleRadius ?: spec.cornerRadius ?: 18
        fontName = spec.font.trim().lowercase()
        backgroundImage = spec.backgroundImage.trim()
        backgroundPluginId = spec.pluginId.trim()
        activeThemeKey = spec.key
        activeThemeName = spec.name
    }

    val WeChatGreen = Color(0xFF07C160)
    val TheaterBg = Color(0xFF241D16)
    val TheaterCard = Color(0xFF33291E)
    val TheaterText = Color(0xFFF3E9D8)
    val Danger = Color(0xFFB3261E)
}

/** #RGB / #RRGGBB / #AARRGGBB（# 可省）容错解析，认不出返回 null。 */
fun parseHexColor(raw: String): Color? {
    val hex = raw.trim().removePrefix("#")
    val full = when (hex.length) {
        3 -> hex.map { "$it$it" }.joinToString("")
        6, 8 -> hex
        else -> return null
    }
    val value = full.toLongOrNull(16) ?: return null
    return if (full.length == 6) Color(0xFF000000 or value) else Color(value)
}

/** a 向 b 混 ratio（0=纯 a，1=纯 b）。 */
fun blend(a: Color, b: Color, ratio: Float): Color {
    val r = ratio.coerceIn(0f, 1f)
    return Color(
        red = a.red + (b.red - a.red) * r,
        green = a.green + (b.green - a.green) * r,
        blue = a.blue + (b.blue - a.blue) * r,
        alpha = 1f,
    )
}

fun luminance(c: Color): Float = 0.2126f * c.red + 0.7152f * c.green + 0.0722f * c.blue

// 0.0.20 弹窗主题统一：色板补全所有 surface 层级，
// 不让 Material 默认淡紫色从弹窗/菜单里漏出来。
private fun scheme() = lightColorScheme(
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

/** 主题字体名 → 字体族；标题默认衬线，正文默认无衬线，主题可整体改。 */
private fun themeFontFamily(name: String, serifDefault: Boolean): FontFamily = when (name) {
    "serif", "song", "宋体", "衬线" -> FontFamily.Serif
    "sans", "sans-serif", "黑体", "无衬线" -> FontFamily.SansSerif
    "mono", "monospace", "等宽" -> FontFamily.Monospace
    "cursive", "handwriting", "手写" -> FontFamily.Cursive
    else -> if (serifDefault) FontFamily.Serif else FontFamily.Default
}

/** 单个文本样式（从 typography 拆出，防大方法寄存器溢出；参数与原构造一致）。 */
private fun textStyleOf(
    family: FontFamily,
    size: androidx.compose.ui.unit.TextUnit,
    weight: FontWeight? = null,
    lineHeight: androidx.compose.ui.unit.TextUnit =
        androidx.compose.ui.unit.TextUnit.Unspecified,
): TextStyle = TextStyle(
    fontFamily = family,
    fontWeight = weight,
    fontSize = size,
    lineHeight = lineHeight,
)

private fun typography(fontName: String): Typography {
    val head = themeFontFamily(fontName, serifDefault = true)
    val body = themeFontFamily(fontName, serifDefault = false)
    return Typography(
        headlineMedium = textStyleOf(head, 26.sp, FontWeight.SemiBold),
        titleLarge = textStyleOf(head, 21.sp, FontWeight.SemiBold),
        titleMedium = textStyleOf(body, 17.sp, FontWeight.SemiBold),
        bodyLarge = textStyleOf(body, 16.sp, lineHeight = 24.sp),
        bodyMedium = textStyleOf(body, 15.sp, lineHeight = 22.sp),
        bodySmall = textStyleOf(body, 13.sp, lineHeight = 19.sp),
        labelMedium = textStyleOf(body, 13.sp, FontWeight.Medium),
    )
}

@Composable
fun TazaiTheme(content: @Composable () -> Unit) {
    // 外观字号（0.1.15）：在系统 fontScale 之上乘一档，全局 sp 一起缩放，
    // 写死的 sp 也生效；标准档倍率 1.0 与旧版完全一致。
    val base = LocalDensity.current
    val density = Density(base.density, base.fontScale * Palette.fontScaleFactor)
    val r = Palette.cornerRadius
    CompositionLocalProvider(LocalDensity provides density) {
        MaterialTheme(
            colorScheme = scheme(),
            typography = typography(Palette.fontName),
            shapes = Shapes(
                extraSmall = androidx.compose.foundation.shape.RoundedCornerShape((r * 0.4f).dp),
                small = androidx.compose.foundation.shape.RoundedCornerShape((r * 0.6f).dp),
                medium = androidx.compose.foundation.shape.RoundedCornerShape(r.dp),
                large = androidx.compose.foundation.shape.RoundedCornerShape((r * 1.2f).dp),
                extraLarge = androidx.compose.foundation.shape.RoundedCornerShape((r * 1.5f).dp),
            ),
            content = content,
        )
    }
}

/** 时段色调：清晨/白天/黄昏/夜晚四档背景渐变；主题包可换背景图/底色。 */
@Composable
fun TimeBackdrop(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
    val themed = Palette.activeThemeKey.isNotEmpty()
    val colors = when {
        themed -> listOf(blend(Palette.Paper, Palette.Accent, 0.08f), Palette.Paper)
        Palette.isDark -> listOf(Color(0xFF241C14), Color(0xFF211A13))
        else -> when (hour) {
            in 5..8 -> listOf(Color(0xFFFBEEDD), Color(0xFFF7F1E6))
            in 9..16 -> listOf(Color(0xFFF9F3E8), Color(0xFFF7F1E6))
            in 17..19 -> listOf(Color(0xFFF6E3CE), Color(0xFFF3E7D8))
            else -> listOf(Color(0xFFEFE6D8), Color(0xFFE9DFCE))
        }
    }
    Box(
        modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(colors))
    ) {
        ThemeBackgroundImage()
        content()
    }
}

/**
 * 背景图相对路径的候选落盘位置（0.1.17）：后端数据根在
 * filesDir/tazai-data（LocalServer 传的 rootDir），插件附件若落盘
 * 按插件 id 分目录；几个常见布局都试，找不到再走附件接口取字节
 * （现有附件存后端库里，接口是既有通路）。路径含 .. 一律拒绝，
 * 不让主题包读到附件目录外面的文件。
 */
fun backgroundImageCandidatePaths(
    filesDirPath: String,
    pluginId: String,
    relativePath: String,
): List<String> {
    val rel = relativePath.trim().removePrefix("./").trimStart('/')
    if (rel.isBlank() || rel.split('/').any { it == ".." }) return emptyList()
    val pid = pluginId.trim().trim('/')
    if (pid.split('/').any { it == ".." }) return emptyList()
    val base = filesDirPath.trimEnd('/')
    val out = mutableListOf<String>()
    if (pid.isNotBlank()) {
        out += "$base/tazai-data/plugins/$pid/attachments/$rel"
        out += "$base/tazai-data/plugin_attachments/$pid/$rel"
        out += "$base/tazai-data/attachments/$pid/$rel"
        out += "$base/tazai-data/plugins/$pid/$rel"
        out += "$base/plugins/$pid/attachments/$rel"
    }
    out += "$base/tazai-data/$rel"
    out += "$base/$rel"
    return out.distinct()
}

/** 主题背景图进程内缓存：切页/切主题回来不重复取图与解码。 */
private val themeBackgroundCache = BitmapLruCache(4)

/**
 * 主题背景图：认本机绝对路径、data: URI 与插件附件相对路径；
 * 相对路径先找落盘文件、再走附件接口，认不出/找不到就不显示，
 * 退回底色渐变，绝不白屏。解码降采样到长边约 1440 并缓存。
 * 图上压一层底色保证文字可读；遮罩在图到之前就先在，
 * 加载前后底色不跳。
 */
@Composable
private fun ThemeBackgroundImage() {
    val source = Palette.backgroundImage
    if (source.isBlank()) return
    val pluginId = Palette.backgroundPluginId
    val filesDirPath = LocalContext.current.filesDir.absolutePath
    // data: URI 可能很长，缓存键只用长度+哈希，不把整串当键存。
    val cacheKey = pluginId + "|" + source.length + "|" + source.hashCode()
    val bitmapState = produceState<android.graphics.Bitmap?>(
        initialValue = themeBackgroundCache[cacheKey],
        cacheKey,
    ) {
        // 键变了（换主题）先对齐到新键的缓存，绝不留上一张背景图。
        value = themeBackgroundCache[cacheKey]
        if (value != null) return@produceState
        value = withContext(Dispatchers.IO) {
            runCatching {
                val bitmap = when {
                    source.startsWith("data:") -> {
                        val b64 = source.substringAfter("base64,", "")
                        if (b64.isBlank()) null else {
                            val bytes = Base64.decode(b64, Base64.DEFAULT)
                            decodeSampledBitmap(bytes, 1440)
                        }
                    }
                    source.startsWith("/") -> decodeSampledBitmapFile(source, 1440)
                    source.startsWith("http://") || source.startsWith("https://") -> null
                    else -> {
                        // 相对路径：先按插件附件目录找落盘文件，
                        // 没有再走既有附件接口（附件存后端库时走这条）。
                        val onDisk = backgroundImageCandidatePaths(
                            filesDirPath, pluginId, source,
                        ).firstOrNull { File(it).isFile }
                        if (onDisk != null) {
                            decodeSampledBitmapFile(onDisk, 1440)
                        } else if (pluginId.isNotBlank()) {
                            Api.pluginAttachment(pluginId, source)
                                ?.let { decodeSampledBitmap(it, 1440) }
                        } else {
                            null
                        }
                    }
                }
                bitmap?.also { themeBackgroundCache.put(cacheKey, it) }
            }.getOrNull()
        }
    }
    val bitmap = bitmapState.value
    if (bitmap != null) {
        Image(
            bitmap = bitmap.asImageBitmap(),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
    }
    Box(Modifier.fillMaxSize().background(Palette.Paper.copy(alpha = 0.55f)))
}
