package com.tazai.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tazai.app.data.Api
import com.tazai.app.data.CharacterDetail
import com.tazai.app.data.CharacterItem
import com.tazai.app.data.DiaryItem
import com.tazai.app.data.RelationshipEvent
import com.tazai.app.data.diaryIsToday
import com.tazai.app.data.journalGridColumns
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * 手账详情页重设计（0.0.24，用户 2026-12-28 定稿）：
 * 大头像打头 → 紧凑三维卡 → 昨天的日记摘录 → 九宫格入口。
 * 组件拆小函数，防大 Composable 寄存器越界（0.0.22 教训）。
 */

/** 大头像 + 名字年龄 + 一句话简介（完整设定只在角色资料页）。 */
@Composable
fun JournalHead(character: CharacterItem, detail: CharacterDetail?) {
    Column(
        Modifier.fillMaxWidth().padding(top = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Avatar(character.name, detail?.avatarPath ?: character.avatarPath, size = 92)
        Spacer(Modifier.height(12.dp))
        Text(
            character.name + (detail?.age?.let { " · $it 岁" } ?: ""),
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        val bio = detail?.summary?.ifBlank { detail.statusLine }
            ?: character.summary.ifBlank { character.statusLine }
        if (bio.isNotBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(
                bio,
                style = MaterialTheme.typography.bodyMedium,
                color = Palette.Muted,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 12.dp),
            )
        }
        Spacer(Modifier.height(6.dp))
        Text(
            "你们是${detail?.relationship ?: character.relationship}，叫你「${detail?.addressTerm ?: character.addressTerm}」",
            style = MaterialTheme.typography.bodySmall,
            color = Palette.Accent,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        val routine = detail?.routineStatus?.ifBlank { character.routineStatus }
            ?: character.routineStatus
        val days = detail?.daysTogether ?: character.daysTogether
        if (routine.isNotBlank() || days != null) {
            Spacer(Modifier.height(3.dp))
            Text(
                listOfNotNull(
                    routine.takeIf { it.isNotBlank() }?.let { "${character.pronoun}现在$it" },
                    days?.let { "相识第 $it 天" },
                ).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = Palette.Muted,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** 紧凑三维卡：一行一维，进度条 + 人话短评，卡题带阶段。 */
@Composable
fun JournalGrowthCard(detail: CharacterDetail) {
    Spacer(Modifier.height(16.dp))
    PaperCard {
        Text(
            t("你们现在") + if (detail.stageName.isNotBlank()) " · ${detail.stageName}" else "",
            style = MaterialTheme.typography.bodySmall,
            color = Palette.Muted,
        )
        Spacer(Modifier.height(8.dp))
        GrowthBarLine(t("亲近"), detail.closeness, detail.closenessText)
        GrowthBarLine(t("信任"), detail.trust, detail.trustText)
        GrowthBarLine(t("主动"), detail.initiative, detail.initiativeText)
        if (detail.emotionText.isNotBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(
                t("现在的心情：") + detail.emotionText +
                    if (detail.emotionReason.isNotBlank()) "（${detail.emotionReason}）" else "",
                style = MaterialTheme.typography.bodySmall,
                color = Palette.Accent,
            )
        }
        if (detail.stageUnlockText.isNotBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(
                detail.stageUnlockText,
                style = MaterialTheme.typography.bodySmall,
                color = Palette.Muted,
            )
        }
        if (detail.stage < 4 && detail.stageNextHint.isNotBlank()) {
            Spacer(Modifier.height(2.dp))
            Text(
                detail.stageNextHint,
                style = MaterialTheme.typography.bodySmall,
                color = Palette.Muted,
            )
        }
    }
}

@Composable
private fun GrowthBarLine(label: String, value: Float, text: String) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.width(40.dp),
        )
        Box(
            Modifier.weight(1f).height(6.dp)
                .clip(RoundedCornerShape(3.dp))
                .background(Palette.AccentSoft),
        ) {
            Box(
                Modifier.fillMaxWidth(value.coerceIn(0f, 1f)).height(6.dp)
                    .clip(RoundedCornerShape(3.dp))
                    .background(Palette.Accent),
            )
        }
        Spacer(Modifier.width(10.dp))
        Text(
            text,
            style = MaterialTheme.typography.bodySmall,
            color = Palette.Accent,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.width(96.dp),
        )
    }
}

/** TA 昨天的日记摘录卡；没有日记时一行空状态，不占大块。点卡进日记页。 */
@Composable
fun JournalDiaryExcerpt(character: CharacterItem, onOpenDiary: () -> Unit) {
    var diaries by remember(character.id) { mutableStateOf<List<DiaryItem>?>(null) }
    LaunchedEffect(character.id) {
        runCatching { Api.diaries(character.id) }.onSuccess { diaries = it }
            .onFailure { diaries = emptyList() }
    }
    val list = diaries ?: return
    val today = remember {
        SimpleDateFormat("yyyy-MM-dd", Locale.CHINA).format(Date())
    }
    val yesterday = remember {
        val cal = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
        SimpleDateFormat("yyyy-MM-dd", Locale.CHINA).format(cal.time)
    }
    val pick = list.firstOrNull { diaryIsToday(it.createdAt, yesterday) }
        ?: list.firstOrNull { diaryIsToday(it.createdAt, today) }
        ?: list.firstOrNull()
    Spacer(Modifier.height(12.dp))
    PaperCard(onClick = onOpenDiary) {
        if (pick == null) {
            Text(
                "${character.pronoun}还没写过日记",
                style = MaterialTheme.typography.bodyMedium,
                color = Palette.Muted,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                "聊够了，${character.pronoun}会在夜里写下今天。点这里去看看。",
                style = MaterialTheme.typography.bodySmall,
                color = Palette.Muted,
            )
        } else {
            val label = when {
                diaryIsToday(pick.createdAt, yesterday) -> "${character.pronoun}昨天的日记"
                diaryIsToday(pick.createdAt, today) -> "${character.pronoun}今天的日记"
                else -> "${character.pronoun}最近的日记"
            }
            Text(label, style = MaterialTheme.typography.bodySmall, color = Palette.Muted)
            Spacer(Modifier.height(6.dp))
            Text(
                "「" + pick.content.trim().replace("\n", " ") + "」",
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

data class JournalGridEntry(
    val title: String,
    val hint: String,
    val showDot: Boolean = false,
    val badgeCount: Int = 0,
    val onClick: () -> Unit,
)

/**
 * 九宫格入口（0.0.24）：正常屏三格一排，小屏/大字号自动两格，
 * 格内文字截断不溢出（用户明确要求防错位）。
 */
@Composable
fun JournalGrid(entries: List<JournalGridEntry>) {
    val fontScale = LocalDensity.current.fontScale
    Spacer(Modifier.height(14.dp))
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val columns = journalGridColumns(maxWidth.value, fontScale)
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            entries.chunked(columns).forEach { rowEntries ->
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    rowEntries.forEach { entry ->
                        JournalGridCell(entry, Modifier.weight(1f))
                    }
                    // 末行不满时补空位，保持格子等宽不错位。
                    repeat(columns - rowEntries.size) {
                        Spacer(Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

@Composable
private fun JournalGridCell(entry: JournalGridEntry, modifier: Modifier) {
    Box(
        modifier
            .clip(RoundedCornerShape(18.dp))
            .background(Palette.Card)
            .clickable { entry.onClick() }
            .padding(horizontal = 8.dp, vertical = 15.dp),
    ) {
        Column(
            Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                entry.title,
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
                color = Palette.Ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                entry.hint,
                fontSize = 11.sp,
                color = Palette.Muted,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (entry.badgeCount > 0) {
            Box(
                Modifier.align(Alignment.TopEnd)
                    .clip(CircleShape)
                    .background(Color(0xFFD95F4B))
                    .padding(horizontal = 6.dp, vertical = 1.dp),
            ) {
                Text("${entry.badgeCount}", color = Color.White, fontSize = 11.sp,
                    fontWeight = FontWeight.Bold)
            }
        } else if (entry.showDot) {
            Box(
                Modifier.align(Alignment.TopEnd)
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(Color(0xFFD95F4B)),
            )
        }
    }
}

private data class StageInfo(val name: String, val unlock: String)

/** 解锁页（0.0.24）：五阶段清单 + 关系变化记录，原手账内信息不丢。 */
@Composable
fun UnlockScreen(
    character: CharacterItem,
    onBack: () -> Unit,
    showMessage: (String) -> Unit,
) {
    var detail by remember(character.id) { mutableStateOf<CharacterDetail?>(null) }
    var relEvents by remember(character.id) {
        mutableStateOf<List<RelationshipEvent>>(emptyList())
    }
    var loading by remember(character.id) { mutableStateOf(true) }
    LaunchedEffect(character.id) {
        runCatching { Api.character(character.id) }
            .onSuccess { detail = it }
            .onFailure { showMessage(t("解锁页加载失败。")) }
        runCatching { Api.relationshipEvents(character.id) }
            .onSuccess { relEvents = it }
        loading = false
    }
    val pronoun = character.pronoun
    val stages = listOf(
        StageInfo(t("初识"), t("礼貌克制的称呼，慢慢记住名字和喜好")),
        StageInfo(t("熟悉"), "称呼随意了些，${pronoun}会主动分享日常小事"),
        StageInfo(t("亲近"), t("专属称呼、主动约聊，解锁小剧场约会场景")),
        StageInfo(t("交心"), t("愿意说秘密和脆弱面，解锁剧场新场景")),
        StageInfo(t("专属"), t("恋人称呼，连续约会与剧场专属场景")),
    )
    val current = detail?.stage ?: character.stage
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 20.dp)) {
        item {
            ScreenHeader(t("关系里解锁的新事"), "和${character.name}走到哪一步了", onBack)
            if (loading) {
                LoadingRow()
            } else {
                PaperCard {
                    stages.forEachIndexed { index, stage ->
                        if (index > 0) Spacer(Modifier.height(12.dp))
                        UnlockStageRow(stage, index, current)
                    }
                }
                val hint = detail?.stageNextHint.orEmpty()
                if (current < 4 && hint.isNotBlank()) {
                    Spacer(Modifier.height(12.dp))
                    Text(
                        hint,
                        style = MaterialTheme.typography.bodyMedium,
                        color = Palette.Muted,
                    )
                }
                if (relEvents.isNotEmpty()) {
                    SectionTitle(t("关系变化"))
                    PaperCard {
                        relEvents.take(10).forEachIndexed { index, event ->
                            if (index > 0) Spacer(Modifier.height(10.dp))
                            Text(event.note, style = MaterialTheme.typography.bodyMedium)
                            val date = event.createdAt.take(10)
                            if (date.isNotBlank()) {
                                Text(
                                    date,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Palette.Muted,
                                )
                            }
                        }
                    }
                }
                Spacer(Modifier.height(32.dp))
            }
        }
    }
}

@Composable
private fun UnlockStageRow(stage: StageInfo, index: Int, current: Int) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        val state = when {
            index < current -> t("已解锁")
            index == current -> t("进行中")
            else -> t("未解锁")
        }
        Column(Modifier.weight(1f)) {
            Text(
                stage.name,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = if (index == current) FontWeight.Bold else FontWeight.Normal,
                color = if (index <= current) Palette.Ink else Palette.Muted,
            )
            Text(
                stage.unlock,
                style = MaterialTheme.typography.bodySmall,
                color = Palette.Muted,
            )
        }
        Spacer(Modifier.width(10.dp))
        Text(
            state,
            style = MaterialTheme.typography.bodySmall,
            color = if (index <= current) Palette.Accent else Palette.Muted,
        )
    }
}
