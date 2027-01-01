package com.tazai.app.ui

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.tazai.app.data.InitialMemory
import com.tazai.app.data.PluginPreview
import com.tazai.app.data.ScopeCharacter
import com.tazai.app.data.appliesToHintText
import com.tazai.app.data.authorSignatureText
import com.tazai.app.data.contentCategories
import com.tazai.app.data.isSignatureMismatch
import com.tazai.app.data.pluginCategoriesText
import com.tazai.app.data.visibleScopeCharacters

/**
 * 扩展包范围/签名/初始记忆的界面件（0.2.0 定版）：
 * 导入确认页「给谁用」按包声明预选、明示可改；作者与签名状态
 * 明示；签名对不上先弹窗提醒，可继续可取消，不强拦。
 */

/** 作者 + 签名状态一行；签名对不上用警示色。 */
@Composable
fun AuthorSignatureLine(author: String, signatureStatus: String) {
    Text(
        t(authorSignatureText(author, signatureStatus)),
        style = MaterialTheme.typography.bodySmall,
        color = if (isSignatureMismatch(signatureStatus)) {
            Palette.Danger
        } else {
            Palette.Muted
        },
    )
}

/** 混装类别明示（单类也直说）；没类别信息就不占行。 */
@Composable
fun PluginCategoriesLine(preview: PluginPreview) {
    val text = pluginCategoriesText(preview.contentCategories())
    if (text.isNotEmpty()) {
        Spacer(Modifier.height(6.dp))
        Text(t(text), style = MaterialTheme.typography.bodyMedium)
    }
}

/** 初始记忆明细：条数 + 每条内容，入住/安装前看清会带进什么。 */
@Composable
fun InitialMemoriesSection(memories: List<InitialMemory>) {
    if (memories.isEmpty()) return
    Spacer(Modifier.height(12.dp))
    Text(t("初始记忆 ${memories.size} 条"), style = MaterialTheme.typography.titleSmall)
    Text(
        t("装好后这些会成为 TA 记得的事，先看清再确认："),
        style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
    )
    memories.forEach { memory ->
        Spacer(Modifier.height(4.dp))
        Text(
            "· " + listOf(memory.title, memory.content)
                .filter { it.isNotBlank() }.joinToString("："),
            style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
        )
    }
}

/**
 * 「给谁用」勾选区：按包声明预选（调用方算好放进 [selected]），
 * 指定角色包模式只列符合的 TA；一个都没勾时明示后果。
 */
@Composable
fun PluginScopePicker(
    preview: PluginPreview,
    characters: List<ScopeCharacter>,
    selected: SnapshotStateList<Long>,
) {
    val visible = visibleScopeCharacters(
        preview.appliesTo, preview.preselectedCharacterIds, characters,
    )
    Spacer(Modifier.height(14.dp))
    Text(t("给谁用"), style = MaterialTheme.typography.titleSmall)
    Text(
        t(appliesToHintText(preview.appliesTo)),
        style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
    )
    if (characters.isEmpty()) {
        Spacer(Modifier.height(6.dp))
        Text(
            t("现在还没有 TA。包可以先装好，等有 TA 了再到扩展包管理里打开。"),
            style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
        )
        return
    }
    if (visible.isEmpty()) {
        Spacer(Modifier.height(6.dp))
        Text(
            t("没找到符合这个包范围的 TA。装好后对谁都不生效，") +
                t("等指定角色包的 TA 入住后，再到扩展包管理里打开。"),
            style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
        )
        return
    }
    visible.forEach { character ->
        ScopeCharacterRow(
            character = character,
            checked = character.id in selected,
            onCheckedChange = { on ->
                if (on) {
                    if (character.id !in selected) selected.add(character.id)
                } else {
                    selected.remove(character.id)
                }
            },
        )
    }
    if (selected.isEmpty()) {
        Text(
            t("现在一个都没选：装好后对谁都不生效，之后可在扩展包管理里再开。"),
            style = MaterialTheme.typography.bodySmall, color = Palette.Danger,
        )
    }
}

@Composable
private fun ScopeCharacterRow(
    character: ScopeCharacter,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked, onCheckedChange = onCheckedChange)
        Text(
            character.name.ifBlank { t("角色 ${character.id}") },
            style = MaterialTheme.typography.bodyLarge,
        )
    }
}

/**
 * 签名对不上时的提醒弹窗：可能被改过，用户可选继续或取消，
 * 不强拦。继续后才进正常导入确认页。
 */
@Composable
fun SignatureMismatchDialog(
    packageName: String,
    onContinue: () -> Unit,
    onCancel: () -> Unit,
) {
    ConfirmDialog(
        title = t("这个包的签名对不上"),
        text = "「$packageName」的签名和包内容对不上，可能被改过。" +
            "来源可信再继续；不放心就取消，不会改动现有数据。",
        confirmLabel = t("继续导入"),
        danger = true,
        onDismiss = onCancel,
        onConfirm = onContinue,
    )
}

/** 管理页主题包提示：绑定只走外观页一套，这里不再按角色开关。 */
@Composable
fun ThemeBindingHint() {
    Spacer(Modifier.height(6.dp))
    Text(
        t("主题不在这里按角色开关。去「我」页的外观里，给哪位 TA 绑哪套主题，") +
            t("以那里为准。"),
        style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
    )
}
