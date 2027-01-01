package com.tazai.app.ui

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.TextFieldColors
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.input.KeyboardType as KbType
import androidx.compose.ui.window.Dialog
import com.tazai.app.data.GENDERS
import androidx.compose.runtime.Composable
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 头像位图缓存（0.0.19 流畅度）：同一头像只解码一次并降采样到约 256px。
 * 旧版每条气泡进屏都在主线程全尺寸解码原图，是聊天滚动卡顿的一大来源。
 * 键带文件修改时间，换头像后自动失效。
 */
private val avatarBitmapCache =
    java.util.Collections.synchronizedMap(
        object : LinkedHashMap<String, android.graphics.Bitmap?>(16, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, android.graphics.Bitmap?>?,
            ): Boolean = size > 24
        }
    )

private fun cachedAvatarBitmap(path: String): android.graphics.Bitmap? {
    val file = File(path)
    val key = path + "@" + file.lastModified() + ":" + file.length()
    if (avatarBitmapCache.containsKey(key)) return avatarBitmapCache[key]
    val bitmap = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= 256 &&
            bounds.outHeight / (sample * 2) >= 256
        ) {
            sample *= 2
        }
        BitmapFactory.decodeFile(
            path,
            BitmapFactory.Options().apply { inSampleSize = sample },
        )
    }.getOrNull()
    avatarBitmapCache[key] = bitmap
    return bitmap
}

/**
 * 降采样倍数（0.1.17）：按长边算，解码后长边不小于 maxDim 的
 * 最大 2 的幂倍数；宽幅图也不会因短边小而全尺寸解码。
 * 尺寸认不出（<=0）或本就不大时返回 1。
 */
fun imageSampleSize(width: Int, height: Int, maxDim: Int): Int {
    if (width <= 0 || height <= 0 || maxDim <= 0) return 1
    val longest = maxOf(width, height)
    var sample = 1
    while (longest / (sample * 2) >= maxDim) sample *= 2
    return sample
}

/** 字节图解码并降采样到长边约 maxDim；认不出返回 null，不抛。 */
internal fun decodeSampledBitmap(bytes: ByteArray, maxDim: Int): android.graphics.Bitmap? =
    runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        BitmapFactory.decodeByteArray(
            bytes, 0, bytes.size,
            BitmapFactory.Options().apply {
                inSampleSize = imageSampleSize(bounds.outWidth, bounds.outHeight, maxDim)
            },
        )
    }.getOrNull()

/** 文件图解码并降采样到长边约 maxDim；文件不在/认不出返回 null，不抛。 */
internal fun decodeSampledBitmapFile(path: String, maxDim: Int): android.graphics.Bitmap? =
    runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        BitmapFactory.decodeFile(
            path,
            BitmapFactory.Options().apply {
                inSampleSize = imageSampleSize(bounds.outWidth, bounds.outHeight, maxDim)
            },
        )
    }.getOrNull()

/**
 * 小型位图 LRU（0.1.17 主题背景/场景图共用）：进程内缓存，
 * 切页回来先拿现成的，不重复取图/解码；超上限淘汰最久未用。
 */
internal class BitmapLruCache(private val maxEntries: Int) {
    private val map = java.util.Collections.synchronizedMap(
        object : LinkedHashMap<String, android.graphics.Bitmap>(8, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, android.graphics.Bitmap>?,
            ): Boolean = size > maxEntries
        }
    )

    operator fun get(key: String): android.graphics.Bitmap? = map[key]

    fun put(key: String, bitmap: android.graphics.Bitmap) {
        map[key] = bitmap
    }
}

/**
 * 首字头像柔和分色（对话页设计稿）：按名字稳定取色，
 * 同一个人永远同色，不同角色一眼分得开。底色浅、字色深，
 * 深色外观下也读得清。图片头像不套底色，只加细边与内环。
 */
private val avatarInitialPalettes: List<Pair<Color, Color>> = listOf(
    Color(0xFFF6DFC4) to Color(0xFFB06A35), // 暖杏
    Color(0xFFDCE7F0) to Color(0xFF5B7A99), // 雾蓝
    Color(0xFFDDE8D8) to Color(0xFF5F7D5A), // 鼠尾草
    Color(0xFFF2DDE0) to Color(0xFFA05C6B), // 藕粉
    Color(0xFFE4DEF0) to Color(0xFF71648F), // 浅紫灰
    Color(0xFFF3E8C8) to Color(0xFF97762F), // 米黄
    Color(0xFFD8ECE8) to Color(0xFF4E7D74), // 青瓷
    Color(0xFFF0DCD2) to Color(0xFFA8644C), // 陶土浅
)

/** 名字 -> 首字头像（底色, 字色）：哈希只看名字本身，稳定不漂移。 */
fun avatarInitialColors(name: String): Pair<Color, Color> {
    var hash = 0
    for (ch in name.trim()) hash = hash * 31 + ch.code
    return avatarInitialPalettes[(hash and Int.MAX_VALUE) % avatarInitialPalettes.size]
}

/** 头像：有图用图，没有用名字首字。名字永远读角色数据，不写死。 */
@Composable
fun Avatar(name: String, avatarPath: String, size: Int = 52) {
    // 首解移后台 IO（B批）：组合期只查缓存，未解码先首字占位。
    // key 带 mtime+大小：同路径换图也重新解码，不显示旧图。
    // 0.1.17：文件 stat 只在路径变化时做一次，不再每次重组都摸磁盘
    // （聊天列表每条气泡一个头像，重组时成串 stat 是滚动卡顿来源之一）。
    val avatarKey = remember(avatarPath) {
        if (avatarPath.isBlank()) "" else {
            val f = File(avatarPath)
            avatarPath + "@" + f.lastModified() + ":" + f.length()
        }
    }
    val bitmapState = produceState<android.graphics.Bitmap?>(
        initialValue = if (avatarKey.isNotBlank()) avatarBitmapCache[avatarKey] else null,
        avatarKey,
    ) {
        value = if (avatarPath.isNotBlank()) {
            withContext(Dispatchers.IO) { cachedAvatarBitmap(avatarPath) }
        } else null
    }
    val bitmap = bitmapState.value
    val (initialBg, initialFg) = avatarInitialColors(name)
    // 设计稿：外圈细边 + 内侧浅环。细边首字头像随字色、图片头像用
    // 主题线色；内环是卡片色浅环，头像在暖纸底上有一圈呼吸感。
    val edgeColor = if (bitmap != null) Palette.FieldBorder.copy(alpha = 0.55f)
        else initialFg.copy(alpha = 0.4f)
    Box(
        Modifier.size(size.dp).clip(CircleShape)
            .border(1.dp, edgeColor, CircleShape)
            .padding(2.dp),
    ) {
        Box(
            Modifier.fillMaxSize().clip(CircleShape).background(initialBg),
            contentAlignment = Alignment.Center,
        ) {
            if (bitmap != null) {
                Image(
                    bitmap = bitmap.asImageBitmap(),
                    contentDescription = name,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize().clip(CircleShape),
                )
            } else {
                Text(
                    text = name.firstOrNull()?.toString() ?: t("角"),
                    color = initialFg,
                    fontSize = (size * 0.42).sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            // 内侧浅环盖在图/底色之上。
            Box(
                Modifier.fillMaxSize().clip(CircleShape)
                    .border(1.5.dp, Palette.Card.copy(alpha = 0.85f), CircleShape)
            )
        }
    }
}

/**
 * 单行自适应字号文字（英文长词防截断/断行）：先按原字号量真实宽度，
 * 放得下就原样显示（中文观感不变）；放不下按比例缩小，最小到
 * minFontSize，仍放不下才省略。调用处须给有限宽（weight/fillMaxWidth）。
 */
@Composable
fun SingleLineFitText(
    text: String,
    style: TextStyle,
    minFontSize: TextUnit,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    textAlign: TextAlign? = null,
) {
    BoxWithConstraints(modifier) {
        val measurer = rememberTextMeasurer()
        val density = LocalDensity.current
        val measuredWidthPx = remember(text, style, measurer) {
            measurer.measure(
                AnnotatedString(text), style, maxLines = 1, softWrap = false,
            ).size.width
        }
        val availableWidthPx = with(density) { maxWidth.toPx() }
        val fittedFontSize = if (measuredWidthPx > 0 && measuredWidthPx > availableWidthPx) {
            (style.fontSize.value * availableWidthPx / measuredWidthPx)
                .coerceIn(minFontSize.value, style.fontSize.value).sp
        } else {
            style.fontSize
        }
        Text(
            text,
            style = style.copy(fontSize = fittedFontSize),
            color = color,
            textAlign = textAlign,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = if (maxWidth == Dp.Infinity) Modifier else Modifier.fillMaxWidth(),
        )
    }
}

/**
 * 未读/计数红徽标：个位数是正圆、两位数以上才胶囊，数字居中。
 * 旧写法只给 Text 改 fontSize、没改继承来的 lineHeight（bodyLarge
 * 的 24sp），再加左右 padding，徽标被拉成竖椭圆；这里固定高、
 * 最小宽等于高、lineHeight 与字号一致，从根上不拉伸。
 * 字号大档时徽标随 fontScale 等比放大（封顶 1.35 倍），数字不被裁。
 */
@Composable
fun UnreadCountBadge(
    count: Int,
    modifier: Modifier = Modifier,
    ringColor: Color? = null,
    fontWeight: FontWeight = FontWeight.SemiBold,
) {
    val label = if (count > 99) "99+" else count.toString()
    val badgeHeight = 18.dp * LocalDensity.current.fontScale.coerceIn(1f, 1.35f)
    val shape = RoundedCornerShape(percent = 50)
    Box(
        modifier
            .height(badgeHeight)
            .widthIn(min = badgeHeight)
            .clip(shape)
            .background(Color(0xFFD95F4B))
            .then(
                if (ringColor != null) Modifier.border(1.5.dp, ringColor, shape)
                else Modifier
            )
            // 个位数不加左右内边距：宽由最小宽=高定死，正圆；
            // 两位数以上才靠内边距撑成胶囊。
            .padding(horizontal = if (label.length > 1) 5.dp else 0.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color = Color.White,
            fontSize = 11.sp,
            lineHeight = 11.sp,
            fontWeight = fontWeight,
            textAlign = TextAlign.Center,
            maxLines = 1,
            softWrap = false,
            style = TextStyle(
                platformStyle = PlatformTextStyle(includeFontPadding = false),
            ),
        )
    }
}

@Composable
fun PaperCard(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    // 0.1.15 列表压扁：对话列表卡片传更小的内边距，默认不变。
    contentPadding: androidx.compose.ui.unit.Dp = 18.dp,
    content: @Composable () -> Unit,
) {
    val cardModifier = if (onClick != null) modifier.clickable { onClick() } else modifier
    Card(
        modifier = cardModifier.fillMaxWidth(),
        // 主题包圆角（默认 18，与旧版一致）。
        shape = RoundedCornerShape(Palette.cornerRadius.dp),
        colors = CardDefaults.cardColors(containerColor = Palette.Card),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
    ) {
        Column(Modifier.padding(contentPadding)) { content() }
    }
}

@Composable
fun SectionTitle(text: String) {
    Text(
        t(text),
        style = MaterialTheme.typography.titleMedium,
        modifier = Modifier.padding(top = 22.dp, bottom = 10.dp),
    )
}

@Composable
fun EmptyState(title: String, hint: String) {
    PaperCard {
        Text(t(title), style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(6.dp))
        Text(t(hint), style = MaterialTheme.typography.bodyMedium, color = Palette.Muted)
    }
}

@Composable
fun LoadingRow(text: String = t("正在打开…")) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 32.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CircularProgressIndicator(Modifier.size(20.dp), color = Palette.Accent, strokeWidth = 2.dp)
        Spacer(Modifier.width(10.dp))
        Text(t(text), color = Palette.Muted)
    }
}

@Composable
fun SwitchRow(
    title: String,
    hint: String,
    checked: Boolean,
    enabled: Boolean = true,
    onChange: (Boolean) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(t(title), style = MaterialTheme.typography.bodyLarge)
            if (hint.isNotBlank()) {
                Spacer(Modifier.height(2.dp))
                Text(
                    t(hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = Palette.Muted,
                    lineHeight = MaterialTheme.typography.bodySmall.lineHeight * 1.25f,
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
    }
}

@Composable
fun ChoiceChips(
    options: List<String>,
    selected: String,
    enabled: Boolean = true,
    onSelect: (String) -> Unit,
) {
    Row(
        Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        options.forEach { option ->
            FilterChip(
                selected = option == selected || t(option) == selected,
                enabled = enabled,
                onClick = { onSelect(option) },
                label = { Text(t(option), maxLines = 1, softWrap = false) },
            )
        }
    }
}

/** 输入框统一配色（界面优化批）：白底+茶色边框，聚焦边框变陶色。 */
@Composable
fun themedFieldColors(): TextFieldColors = OutlinedTextFieldDefaults.colors(
    focusedContainerColor = Palette.FieldBg,
    unfocusedContainerColor = Palette.FieldBg,
    disabledContainerColor = Palette.FieldBg,
    focusedBorderColor = Palette.Accent,
    unfocusedBorderColor = Palette.FieldBorder,
    disabledBorderColor = Palette.Line,
    focusedTextColor = Palette.Ink,
    unfocusedTextColor = Palette.Ink,
    disabledTextColor = Palette.Muted,
    cursorColor = Palette.Accent,
    focusedPlaceholderColor = Palette.Muted,
    unfocusedPlaceholderColor = Palette.Muted,
)

@Composable
fun LabeledField(
    label: String,
    value: String,
    onChange: (String) -> Unit,
    hint: String = "",
    singleLine: Boolean = true,
    minLines: Int = 1,
    keyboardType: KeyboardType = KeyboardType.Text,
    password: Boolean = false,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Text(t(label), style = MaterialTheme.typography.labelMedium, color = Palette.Muted)
        Spacer(Modifier.height(6.dp))
        OutlinedTextField(
            value = value,
            onValueChange = onChange,
            modifier = Modifier.fillMaxWidth(),
            placeholder = if (hint.isNotBlank()) ({ Text(t(hint), color = Palette.Muted) }) else null,
            singleLine = singleLine,
            minLines = minLines,
            keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
            visualTransformation = if (password) {
                androidx.compose.ui.text.input.PasswordVisualTransformation()
            } else {
                androidx.compose.ui.text.input.VisualTransformation.None
            },
            shape = RoundedCornerShape(14.dp),
            colors = themedFieldColors(),
        )
    }
}

/**
 * 主题弹窗（0.0.20 全应用统一）：暖纸底圆角卡片，不用系统 Material 默认弹窗。
 * dark=true 为小剧场深茶墨版。
 */
@Composable
fun ThemedDialog(
    title: String,
    onDismiss: () -> Unit,
    dark: Boolean = false,
    content: @Composable () -> Unit,
    buttons: @Composable () -> Unit,
) {
    Dialog(onDismissRequest = onDismiss) {
        Card(
            shape = RoundedCornerShape((Palette.cornerRadius + 6).dp),
            colors = CardDefaults.cardColors(
                containerColor = if (dark) Palette.TheaterCard else Palette.Card,
            ),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(horizontal = 22.dp, vertical = 20.dp)) {
                Text(
                    t(title),
                    style = MaterialTheme.typography.titleLarge,
                    color = if (dark) Palette.TheaterText else Palette.Ink,
                )
                Spacer(Modifier.height(12.dp))
                content()
                Spacer(Modifier.height(20.dp))
                buttons()
            }
        }
    }
}

/** 弹窗双按钮并排：取消浅底 / 主操作暖陶实底（危险操作同实底）。 */
@Composable
fun DialogButtons(
    confirmLabel: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    dismissLabel: String = t("取消"),
    confirmEnabled: Boolean = true,
    dismissEnabled: Boolean = true,
    dark: Boolean = false,
) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedButton(
            onClick = onDismiss,
            enabled = dismissEnabled,
            modifier = Modifier.weight(1f).height(46.dp),
            shape = RoundedCornerShape(16.dp),
            colors = ButtonDefaults.outlinedButtonColors(
                containerColor = if (dark) Palette.TheaterBg else Palette.AccentSoft,
                contentColor = if (dark) Palette.TheaterText else Palette.Ink,
            ),
            border = null,
        ) {
            // 英文长按钮词单行自适应缩小，不在固定高按钮里断两行被裁。
            SingleLineFitText(
                t(dismissLabel),
                style = MaterialTheme.typography.labelLarge,
                minFontSize = 12.sp,
                textAlign = TextAlign.Center,
            )
        }
        Button(
            onClick = onConfirm,
            enabled = confirmEnabled,
            modifier = Modifier.weight(1f).height(46.dp),
            shape = RoundedCornerShape(16.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = Palette.Accent,
                contentColor = Color.White,
            ),
        ) {
            SingleLineFitText(
                t(confirmLabel),
                style = MaterialTheme.typography.labelLarge,
                minFontSize = 12.sp,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
fun ConfirmDialog(
    title: String,
    text: String,
    confirmLabel: String,
    danger: Boolean = false,
    confirmEnabled: Boolean = true,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    ThemedDialog(
        title = title,
        onDismiss = onDismiss,
        content = {
            Text(
                t(text),
                style = MaterialTheme.typography.bodyMedium,
                color = Palette.Ink.copy(alpha = 0.78f),
            )
        },
        buttons = {
            DialogButtons(
                confirmLabel = confirmLabel,
                onDismiss = onDismiss,
                onConfirm = onConfirm,
                confirmEnabled = confirmEnabled,
                dismissEnabled = confirmEnabled,
            )
        },
    )
}

/** 主题菜单项：图标 + 文案。 */
data class ThemedMenuItem(val icon: String, val label: String, val onClick: () -> Unit)

/**
 * 主题菜单（0.0.20）：暖纸底圆角浮层、带图标、同色系分隔线。
 * 锚点由调用方放在 Box/Column 里（与 DropdownMenu 相同用法）。
 */
@Composable
fun ThemedMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    items: List<ThemedMenuItem>,
) {
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        containerColor = Palette.Card,
        shape = RoundedCornerShape(18.dp),
        shadowElevation = 8.dp,
    ) {
        items.forEachIndexed { index, item ->
            if (index > 0) {
                HorizontalDivider(color = Palette.Line, thickness = 1.dp)
            }
            DropdownMenuItem(
                text = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(item.icon, style = MaterialTheme.typography.bodyLarge,
                            maxLines = 1, softWrap = false)
                        Spacer(Modifier.width(10.dp))
                        Text(t(item.label), style = MaterialTheme.typography.bodyLarge,
                            color = Palette.Ink, maxLines = 1,
                            overflow = TextOverflow.Ellipsis)
                    }
                },
                onClick = item.onClick,
            )
        }
    }
}

/** 性别下拉（女/男/其他），主题菜单样式。未知（空）显示「请选择」，不默认女。 */
@Composable
fun GenderDropdown(gender: String, onSelect: (String) -> Unit, modifier: Modifier = Modifier) {
    var open by remember { mutableStateOf(false) }
    Column(modifier) {
        Text(t("性别"), style = MaterialTheme.typography.labelMedium, color = Palette.Muted)
        Spacer(Modifier.height(6.dp))
        Box {
            // 与同页输入框一致（界面优化批）：白底+茶色边框、14dp 圆角，
            // 展开时边框变陶色。捏角色/导入/角色资料三处共用。
            Row(
                Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(Palette.FieldBg)
                    .border(
                        1.dp,
                        if (open) Palette.Accent else Palette.FieldBorder,
                        RoundedCornerShape(14.dp),
                    )
                    .clickable { open = true }
                    .padding(horizontal = 14.dp, vertical = 15.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    if (gender.isBlank()) t("请选择") else t(gender),
                    style = MaterialTheme.typography.bodyLarge,
                    color = if (gender.isBlank()) Palette.Danger else Palette.Ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text("▾", color = Palette.Accent, maxLines = 1, softWrap = false)
            }
            ThemedMenu(
                expanded = open,
                onDismiss = { open = false },
                items = GENDERS.map { g ->
                    ThemedMenuItem(if (g == gender) "✓" else "　", g) {
                        open = false
                        onSelect(g)
                    }
                },
            )
        }
    }
}

/** 年龄与性别同一行（新建/导入/资料页共用，0.0.20）。 */
@Composable
fun AgeGenderRow(
    ageLabel: String,
    age: String,
    onAgeChange: (String) -> Unit,
    gender: String,
    onGenderChange: (String) -> Unit,
) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.weight(1.4f)) {
            LabeledField(
                ageLabel, age,
                { onAgeChange(it.filter { ch -> ch.isDigit() }.take(3)) },
                t("年龄"), keyboardType = KbType.Number,
            )
        }
        GenderDropdown(gender, onGenderChange, Modifier.weight(1f).padding(top = 6.dp))
    }
}

/** 头像文件落盘目录。 */
fun avatarDir(filesDir: File): File = File(filesDir, "avatars").apply { mkdirs() }

/**
 * 二级页分区卡（0.1.14，照分区设计稿）：标题+说明+内容；
 * 从「我」页子行直达时 highlighted=true，陶色边框+「落到这里」徽标。
 */
@Composable
fun SettingsSectionCard(
    title: String,
    subtitle: String = "",
    highlighted: Boolean = false,
    content: @Composable () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth()
            .border(
                if (highlighted) 1.5.dp else 0.dp,
                if (highlighted) Palette.Accent else Color.Transparent,
                RoundedCornerShape(18.dp),
            ),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = Palette.Card),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
    ) {
        Column(Modifier.padding(18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(t(title), style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f))
                if (highlighted) {
                    Box(
                        Modifier.clip(RoundedCornerShape(999.dp))
                            .background(Palette.Accent)
                            .padding(horizontal = 8.dp, vertical = 2.dp)
                    ) {
                        Text(t("落到这里"), color = Color.White,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1, softWrap = false)
                    }
                }
            }
            if (subtitle.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(t(subtitle), style = MaterialTheme.typography.bodySmall, color = Palette.Muted)
            }
            Spacer(Modifier.height(10.dp))
            content()
        }
    }
}
