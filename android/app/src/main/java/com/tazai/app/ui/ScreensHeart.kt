package com.tazai.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.tazai.app.data.Api
import com.tazai.app.data.CharacterItem
import com.tazai.app.data.HeartItem
import com.tazai.app.data.friendlyError
import kotlinx.coroutines.launch

/**
 * TA 的心事（0.1.13 界面批，照已批准设计稿）：
 * 心愿卡（想要/想做，带原话与来源，标记实现盖章挪到已实现区）、
 * 抱怨卡（温和措辞，看过即消）、空状态。
 * 入口：手账九宫格心事格子（数字徽标）+ 聊天顶栏信封红点。
 * 本件独立文件+独立提交，可单独回滚。
 */
@Composable
fun HeartScreen(
    character: CharacterItem,
    onBack: () -> Unit,
    showMessage: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var items by remember { mutableStateOf<List<HeartItem>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }

    fun reload() {
        scope.launch {
            runCatching { Api.hearts(character.id) }
                .onSuccess { items = it }
                .onFailure { showMessage(friendlyError(it, t("心事加载失败。"))) }
            loading = false
        }
    }
    LaunchedEffect(character.id) { reload() }

    fun resolve(item: HeartItem, action: String) {
        scope.launch {
            runCatching { Api.resolveHeart(item.id, action) }
                .onSuccess {
                    reload()
                    showMessage(
                        if (action == "done") "记下了，${character.name}的心愿实现了。"
                        else "知道了，${character.pronoun}会感受到的。"
                    )
                }
                .onFailure { showMessage(friendlyError(it, t("没能保存，再试一次。"))) }
        }
    }

    val openWishes = items.filter { it.kind == "wish" && it.status == "open" }
    val openComplaints = items.filter { it.kind == "complaint" && it.status == "open" }
    val doneWishes = items.filter { it.kind == "wish" && it.status == "done" }

    LazyColumn(
        Modifier.fillMaxSize().padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            ScreenHeader("${character.name}的心事", "心愿和抱怨，都摆到台面上", onBack)
            if (loading) LoadingRow()
        }
        if (!loading && openWishes.isEmpty() && openComplaints.isEmpty() && doneWishes.isEmpty()) {
            item {
                EmptyState(
                    t("还没有心事"),
                    "${character.name}在聊天或日记里说起想要什么、有什么小不满时，会记在这里。",
                )
            }
        }
        if (openWishes.isNotEmpty()) {
            item { SectionTitle(t("心愿")) }
            items(openWishes, key = { it.id }) { item ->
                HeartCard(item, actionLabel = t("标记实现")) { resolve(item, "done") }
            }
        }
        if (openComplaints.isNotEmpty()) {
            item { SectionTitle(t("小抱怨")) }
            items(openComplaints, key = { it.id }) { item ->
                HeartCard(item, actionLabel = t("知道了")) { resolve(item, "seen") }
            }
        }
        if (doneWishes.isNotEmpty()) {
            item { SectionTitle(t("已实现")) }
            items(doneWishes, key = { it.id }) { item ->
                HeartCard(item, actionLabel = null, stamp = t("已实现")) {}
            }
        }
        item { Spacer(Modifier.height(32.dp)) }
    }
}

@Composable
private fun HeartCard(
    item: HeartItem,
    actionLabel: String?,
    stamp: String? = null,
    onAction: () -> Unit,
) {
    PaperCard {
        Row(verticalAlignment = Alignment.Top) {
            Text(if (item.kind == "wish") "🌟" else "💭",
                style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    "「${item.content}」",
                    style = MaterialTheme.typography.bodyLarge,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    t(
                        listOf(item.source, item.createdAt.take(10))
                            .filter { it.isNotBlank() }.joinToString(" · ")
                    ),
                    style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                )
            }
            if (stamp != null) {
                Box(
                    Modifier.clip(RoundedCornerShape(8.dp))
                        .background(Palette.AccentSoft)
                        .padding(horizontal = 8.dp, vertical = 4.dp)
                ) {
                    Text(t(stamp), color = Palette.Accent, fontWeight = FontWeight.Bold,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1, softWrap = false)
                }
            }
        }
        if (actionLabel != null) {
            Spacer(Modifier.height(12.dp))
            if (item.kind == "wish") {
                Button(
                    onClick = onAction, modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = Palette.Accent),
                ) { Text(t(actionLabel)) }
            } else {
                OutlinedButton(onClick = onAction, modifier = Modifier.fillMaxWidth()) {
                    Text(t(actionLabel))
                }
            }
        }
    }
}
