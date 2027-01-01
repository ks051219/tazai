package com.tazai.app.ui

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.tazai.app.data.Api
import com.tazai.app.data.CharacterItem
import com.tazai.app.data.LifeLineInfo
import com.tazai.app.data.friendlyError
import kotlinx.coroutines.launch

/**
 * 手账生活线卡（0.1.16）：一周生活线（本周在忙的事+今日推进）、
 * 共同小事邀请（一起吧/下次吧）、心愿纪念物（日期+原话）。
 * 模式关掉对应开关时整卡不显示（已有数据不删，打开恢复）。
 */
@Composable
fun LifeLineCard(
    character: CharacterItem,
    showMessage: (String) -> Unit,
    showWeekly: Boolean = true,
    showShared: Boolean = true,
) {
    val scope = rememberCoroutineScope()
    var info by remember(character.id) { mutableStateOf<LifeLineInfo?>(null) }
    var busy by remember(character.id) { mutableStateOf(false) }

    fun reload() {
        scope.launch {
            runCatching { Api.lifeLine(character.id) }
                .onSuccess { info = it }
                .onFailure { /* 生活线加载失败不挡手账 */ }
        }
    }
    LaunchedEffect(character.id) { reload() }

    val data = info ?: return
    // 按模式开关分段隐藏（0.1.18）：关掉的段不显示，数据不删。
    val weekly = if (showWeekly) data.weekly else null
    val invite = if (showShared) {
        data.sharedMoments.firstOrNull { it.status == "invited" }
    } else null
    val doneMoments = if (showShared) {
        data.sharedMoments.filter { it.status == "done" }.take(3)
    } else emptyList()
    if (weekly == null && invite == null && data.keepsakes.isEmpty() &&
        doneMoments.isEmpty()
    ) {
        return
    }

    Spacer(Modifier.height(14.dp))
    PaperCard {
        Text(
            if (weekly != null) t("这周的生活") else t("一起的小事"),
            style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
        )
        if (weekly != null) {
            Spacer(Modifier.height(6.dp))
            Text(weekly.title, style = MaterialTheme.typography.bodyLarge)
            if (weekly.detail.isNotBlank()) {
                Text(weekly.detail, style = MaterialTheme.typography.bodySmall, color = Palette.Muted)
            }
            if (weekly.todayBeat.isNotBlank() && weekly.status != "quiet") {
                Spacer(Modifier.height(4.dp))
                Text(
                    t("今天（第 ${weekly.dayIndex + 1}/7 天）：${weekly.todayBeat}"),
                    style = MaterialTheme.typography.bodyMedium, color = Palette.Accent,
                )
            }
        }
        if (invite != null) {
            Spacer(Modifier.height(12.dp))
            Text(
                t("${character.name}想${invite.title}，你愿意一起吗？"),
                style = MaterialTheme.typography.bodyLarge,
            )
            Spacer(Modifier.height(8.dp))
            Row {
                Button(
                    onClick = {
                        if (busy) return@Button
                        busy = true
                        scope.launch {
                            runCatching { Api.respondSharedMoment(invite.id, "done") }
                                .onSuccess {
                                    showMessage(t("记下了，这是你们一起做的小事。"))
                                    reload()
                                }
                                .onFailure { showMessage(friendlyError(it, t("没记上，再试一次。"))) }
                            busy = false
                        }
                    },
                    enabled = !busy,
                    colors = ButtonDefaults.buttonColors(containerColor = Palette.Accent),
                ) { Text(t("一起吧")) }
                Spacer(Modifier.width(10.dp))
                OutlinedButton(
                    onClick = {
                        if (busy) return@OutlinedButton
                        busy = true
                        scope.launch {
                            runCatching { Api.respondSharedMoment(invite.id, "decline") }
                                .onSuccess {
                                    showMessage(t("好，下次再说。"))
                                    reload()
                                }
                                .onFailure { showMessage(friendlyError(it, t("没记上，再试一次。"))) }
                            busy = false
                        }
                    },
                    enabled = !busy,
                ) { Text(t("下次吧")) }
            }
        }
        if (doneMoments.isNotEmpty()) {
            Spacer(Modifier.height(12.dp))
            Text(t("一起做过的小事"), fontWeight = FontWeight.SemiBold)
            doneMoments.forEach { moment ->
                Text(
                    "· ${moment.title}",
                    style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
                )
            }
        }
        if (data.keepsakes.isNotEmpty()) {
            Spacer(Modifier.height(12.dp))
            Text(t("心愿纪念物"), fontWeight = FontWeight.SemiBold)
            data.keepsakes.take(3).forEach { keepsake ->
                Spacer(Modifier.height(4.dp))
                Text(
                    "「${keepsake.quote.ifBlank { keepsake.title }}」",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    t("${keepsake.keptDate} 实现，留在这里"),
                    style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                )
            }
            if (data.keepsakes.size > 3) {
                Text(
                    t("还有 ${data.keepsakes.size - 3} 件纪念物收着"),
                    style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                )
            }
        }
    }
}
