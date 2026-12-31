package com.tazai.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * emoji 面板（0.1.13 界面批，照已批准设计稿）：
 * 六页签（最近/表情/手势/爱心/日常/食物）、8 列可滑网格、
 * 最近使用置顶（点过的排最前，本机保存）、点选插入输入框、
 * 页签右侧退格；发送后不收起可连发，点输入框切回键盘。
 * 本件独立文件+独立提交，可单独回滚。
 */
private val EMOJI_CATEGORIES: List<Pair<String, List<String>>> = listOf(
    "表情" to listOf(
        "😀","😁","😂","🤣","😊","😍","😘","😎","🥰","😋","😜","🤪","😌","😴","🤔","🤨",
        "😐","🙄","😏","😣","😥","😮","🤐","😯","😪","😫","🥱","😴","😌","😛","😜","😝",
        "🤤","😒","😓","😔","😕","🙃","🤑","😲","☹️","🙁","😖","😞","😟","😤","😢","😭",
        "😦","😧","😨","😩","🤯","😬","😰","😱","🥵","🥶","😳","🤪","😵","🥴","😠","😡",
        "🤬","😷","🤒","🤕","🤢","🤮","🤧","😇","🥳","🥺","🤠","🤡","🤥","🤫","🤭","🧐",
    ),
    "手势" to listOf(
        "👋","🤚","🖐️","✋","🖖","👌","🤌","🤏","✌️","🤞","🤟","🤘","🤙","👈","👉","👆",
        "🖕","👇","☝️","👍","👎","✊","👊","🤛","🤜","👏","🙌","👐","🤲","🤝","🙏","✍️",
        "💅","🤳","💪","🦾","🦿","🦵","🦶","👂","🦻","👃","🧠","🦷","🦴","👀","👁️","👅",
    ),
    "爱心" to listOf(
        "❤️","🧡","💛","💚","💙","💜","🖤","🤍","🤎","💔","❣️","💕","💞","💓","💗","💖",
        "💘","💝","💟","♥️","💌","💋","👄","🫦","🌹","🥀","🌷","💐","🌸","🌺","🌻","🌼",
    ),
    "日常" to listOf(
        "☀️","🌙","⭐","🌟","💫","✨","⚡","🔥","💧","🌊","❄️","☃️","🌈","☁️","⛅","🌧️",
        "🏠","🚗","✈️","🚲","🎁","🎈","🎉","🎊","📱","💻","📷","🎵","🎶","📚","✏️","📌",
        "⏰","⌛","💡","🔑","🛏️","🛋️","🚿","🧸","🪴","🐱","🐶","🐰","🐼","🦊","🐻","🐷",
    ),
    "食物" to listOf(
        "🍎","🍐","🍊","🍋","🍉","🍇","🍓","🫐","🍒","🍑","🥭","🍍","🥥","🥝","🍅","🍆",
        "🥑","🥦","🥬","🥒","🌶️","🌽","🥕","🧄","🧅","🥔","🍠","🥐","🍞","🥖","🧀","🥚",
        "🍳","🥞","🧇","🥓","🍔","🍟","🍕","🌭","🥪","🌮","🌯","🥗","🍿","🧈","🥫","🍱",
        "🍜","🍝","🍣","🍤","🍙","🍚","🍛","🍲","🥟","🍦","🍧","🍨","🍩","🍪","🎂","🍰",
        "🧁","🥧","🍫","🍬","🍭","🍮","🍯","☕","🍵","🧋","🥤","🍺","🍻","🥂","🍷","🥃",
    ),
)

private fun loadRecentEmoji(context: android.content.Context): List<String> =
    context.getSharedPreferences("tazai_ui", android.content.Context.MODE_PRIVATE)
        .getString("recent_emoji", "")?.split(" ")?.filter { it.isNotBlank() } ?: emptyList()

private fun saveRecentEmoji(context: android.content.Context, recent: List<String>) {
    context.getSharedPreferences("tazai_ui", android.content.Context.MODE_PRIVATE)
        .edit().putString("recent_emoji", recent.joinToString(" ")).apply()
}

@Composable
fun EmojiPanel(onPick: (String) -> Unit, onBackspace: () -> Unit) {
    val context = LocalContext.current
    var recent by remember { mutableStateOf(loadRecentEmoji(context)) }
    var tab by remember { mutableStateOf(if (recent.isEmpty()) "表情" else "最近") }
    val tabs = listOf("最近") + EMOJI_CATEGORIES.map { it.first }
    val items = if (tab == "最近") recent
    else EMOJI_CATEGORIES.firstOrNull { it.first == tab }?.second ?: emptyList()

    Column(
        Modifier.fillMaxWidth().background(Palette.Card)
            .padding(horizontal = 12.dp, vertical = 8.dp)
    ) {
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            tabs.forEach { name ->
                Box(
                    Modifier.clip(RoundedCornerShape(999.dp))
                        .background(if (tab == name) Palette.AccentSoft else Palette.Paper)
                        .clickable { tab = name }
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Text(
                        t(name),
                        color = if (tab == name) Palette.Accent else Palette.Muted,
                        fontWeight = if (tab == name) FontWeight.Bold else FontWeight.Normal,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
            Spacer(Modifier.weight(1f))
            Text(
                "⌫", fontSize = 20.sp, color = Palette.Muted,
                modifier = Modifier.clickable { onBackspace() }.padding(6.dp),
            )
        }
        Spacer(Modifier.height(6.dp))
        if (items.isEmpty()) {
            Text(
                t("还没有最近用的，点几个就会排在这里。"),
                style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                modifier = Modifier.padding(vertical = 18.dp),
            )
        } else {
            LazyVerticalGrid(
                columns = GridCells.Fixed(8),
                modifier = Modifier.fillMaxWidth().height(196.dp),
            ) {
                items(items) { emoji ->
                    Box(
                        Modifier.size(44.dp).clip(RoundedCornerShape(10.dp))
                            .clickable {
                                recent = (listOf(emoji) + recent.filterNot { it == emoji }).take(32)
                                saveRecentEmoji(context, recent)
                                onPick(emoji)
                            },
                        contentAlignment = Alignment.Center,
                    ) { Text(emoji, fontSize = 24.sp) }
                }
            }
        }
    }
}
