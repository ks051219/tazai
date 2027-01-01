package com.tazai.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tazai.app.data.CHARACTER_MODES
import com.tazai.app.data.MEMORY_TIERS
import com.tazai.app.data.ModeSwitches
import com.tazai.app.data.characterModeHint
import com.tazai.app.data.defaultModeSwitches
import com.tazai.app.data.memoryTierHint
import com.tazai.app.data.memoryTierLabel
import com.tazai.app.data.normalizeCharacterMode
import com.tazai.app.data.normalizeMemoryTier

/**
 * 角色模式预设前端（0.1.15）：创建/导入确认选三档，资料页可改 + 单项开关。
 * 选预设 = 开关重置为该档默认；之后逐个开关改动不改变预设名。
 * mode（long/light/oneshot）与 mode_switches 随创建/导入/更新发送。
 */
@Composable
fun ModePicker(
    mode: String,
    switches: ModeSwitches,
    onChange: (String, ModeSwitches) -> Unit,
    showSwitches: Boolean = false,
) {
    val current = normalizeCharacterMode(mode)
    Column {
        Text(
            t("想怎么和 TA 相处？"),
            style = MaterialTheme.typography.labelMedium, color = Palette.Muted,
        )
        Spacer(Modifier.height(8.dp))
        CHARACTER_MODES.forEach { (value, label) ->
            ModeOptionRow(
                // 模式名/说明是中文原文键，过 t() 英文才显示得出来；
                // 查不到词条回退中文，中文观感不变。
                label = t(label),
                hint = t(characterModeHint(value)),
                selected = value == current,
            ) { onChange(value, defaultModeSwitches(value)) }
        }
        if (showSwitches) {
            ModeSwitchList(current, switches, onChange)
        }
    }
}

/**
 * 记性性格五档选择（捏角色性格步）：默认均衡，只露人话档名与
 * 一句话说明，不露数字。档位随创建发送，之后只读展示。
 */
@Composable
fun MemoryTierPicker(tier: String, onChange: (String) -> Unit) {
    val current = normalizeMemoryTier(tier)
    Column {
        Text(
            t("记性是什么性格？"),
            style = MaterialTheme.typography.labelMedium, color = Palette.Muted,
        )
        Spacer(Modifier.height(8.dp))
        MEMORY_TIERS.forEach { (value, label) ->
            ModeOptionRow(
                label = t(label),
                hint = t(memoryTierHint(value)),
                selected = value == current,
            ) { onChange(value) }
        }
    }
}

/** 记性性格只读一行（手账关系卡/资料页/导入预览共用口径）。 */
@Composable
fun MemoryTierLine(tier: String, showHint: Boolean = true) {
    val label = t(memoryTierLabel(tier))
    Text(
        t("记性性格：") + label +
            if (showHint) " · " + t(memoryTierHint(tier)) else "",
        style = MaterialTheme.typography.bodySmall,
        color = Palette.Muted,
    )
}

/** 模式单项开关组（从 ModePicker 拆出，纯 UI，防大方法寄存器溢出）。 */
@Composable
private fun ModeSwitchList(
    current: String,
    switches: ModeSwitches,
    onChange: (String, ModeSwitches) -> Unit,
) {
    Spacer(Modifier.height(6.dp))
    Text(
        t("单项开关（改了不影响上面的预设名）"),
        style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
    )
    ModeSwitchRow(t("主动找我"), t("TA 会按主动频率先开口"), switches.proactive) {
        onChange(current, switches.copy(proactive = it))
    }
    ModeSwitchRow(t("长期记忆"), t("记住重要的事，小事慢慢淡去"), switches.memory) {
        onChange(current, switches.copy(memory = it))
    }
    ModeSwitchRow(t("写日记"), t("TA 把日子写进手账"), switches.diary) {
        onChange(current, switches.copy(diary = it))
    }
    ModeSwitchRow(t("关系成长"), t("亲近程度与阶段随相处变化"), switches.growth) {
        onChange(current, switches.copy(growth = it))
    }
    ModeSwitchRow(t("随机事件"), t("扩展包的随机事件会找上 TA"), switches.randomEvents) {
        onChange(current, switches.copy(randomEvents = it))
    }
    ModeSwitchRow(t("一周生活线"), t("TA 每周有一件在忙的事，每天推进一点"), switches.weeklyLine) {
        onChange(current, switches.copy(weeklyLine = it))
    }
    ModeSwitchRow(t("共同小事"), t("TA 会邀请你一起散步、听歌、做饭"), switches.sharedMoments) {
        onChange(current, switches.copy(sharedMoments = it))
    }
}

@Composable
private fun ModeOptionRow(
    label: String, hint: String, selected: Boolean, onClick: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp)
            .clip(RoundedCornerShape(Palette.cornerRadius.dp))
            .background(if (selected) Palette.AccentSoft else Palette.Card)
            .border(
                1.dp, if (selected) Palette.Accent else Palette.Line,
                RoundedCornerShape(Palette.cornerRadius.dp),
            )
            .clickable { onClick() }.padding(horizontal = 14.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(t(label), fontWeight = FontWeight.SemiBold,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(t(hint), style = MaterialTheme.typography.bodySmall, color = Palette.Muted)
        }
        if (selected) {
            Spacer(Modifier.width(8.dp))
            Text("✓", color = Palette.Accent, fontWeight = FontWeight.Bold,
                maxLines = 1, softWrap = false)
        }
    }
}

@Composable
private fun ModeSwitchRow(
    title: String, hint: String, checked: Boolean, onChange: (Boolean) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(t(title), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
            Text(t(hint), style = MaterialTheme.typography.bodySmall, color = Palette.Muted)
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
    HorizontalDivider(color = Palette.Line.copy(alpha = 0.6f))
}
