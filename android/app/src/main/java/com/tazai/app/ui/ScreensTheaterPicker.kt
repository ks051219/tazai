package com.tazai.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tazai.app.data.CharacterItem
import com.tazai.app.data.LOCKED_GREETING_PREVIEW
import com.tazai.app.data.TheaterActiveSession
import com.tazai.app.data.TheaterGreeting
import com.tazai.app.data.TheaterPersona
import com.tazai.app.data.SerialProgress
import com.tazai.app.data.TheaterScene
import com.tazai.app.data.levelLabel

/**
 * 选场景页重做（0.1.8，定稿设计稿）：第一步二选一「卡片开场 / 场景开场」，
 * 选完下面弹出左右滑卡；身份只留「我自己」+ 新增；底部固定摘要与开始。
 * 一屏内完成，滑卡居中、相邻露边、带计数。
 */
@Composable
fun TheaterPickerScreen(
    character: CharacterItem,
    scenes: List<TheaterScene>,
    greetings: List<TheaterGreeting>,
    personas: List<TheaterPersona>,
    activeSession: TheaterActiveSession?,
    theaterLevelAvailable: Boolean,
    serialProgress: List<SerialProgress> = emptyList(),
    loadingScenes: Boolean,
    starting: Boolean,
    greetingIndex: Int,
    onSelectGreeting: (Int) -> Unit,
    selectedPersonaId: Long,
    onSelectPersona: (Long) -> Unit,
    newPersonaName: String,
    onNewPersonaNameChange: (String) -> Unit,
    newPersonaDesc: String,
    onNewPersonaDescChange: (String) -> Unit,
    onDeletePersona: (TheaterPersona) -> Unit,
    onResume: () -> Unit,
    onBack: () -> Unit,
    onStart: (TheaterScene) -> Unit,
    onSaveScene: (sceneId: String, title: String, subtitle: String, prompt: String, level: String) -> Unit,
    onDeleteScene: (TheaterScene) -> Unit,
    onAddGreeting: () -> Unit,
    onEditGreeting: (Int) -> Unit,
    onDeleteGreeting: (Int) -> Unit,
) {
    var mode by remember(character.id) { mutableStateOf<String?>(null) }
    var scenePage by remember(character.id) { mutableStateOf(0) }
    var editingScene by remember(character.id) { mutableStateOf<TheaterScene?>(null) }
    var addingScene by remember(character.id) { mutableStateOf(false) }
    var sceneToDelete by remember(character.id) { mutableStateOf<TheaterScene?>(null) }

    val cardScene = scenes.firstOrNull { it.isCardOpening }
    val stageScenes = scenes.filterNot { it.isCardOpening }
    val currentScene = stageScenes.getOrNull(scenePage.coerceIn(0, (stageScenes.size - 1).coerceAtLeast(0)))
    val currentGreeting = greetings.firstOrNull { it.index == greetingIndex } ?: greetings.firstOrNull()

    val startEnabled = !starting && !loadingScenes && when (mode) {
        "card" -> cardScene != null && !cardScene.locked &&
            currentGreeting != null && !currentGreeting.locked
        "scene" -> currentScene != null && !currentScene.locked
        else -> false
    }
    val summary = when {
        mode == null -> t("先选一种开场方式")
        mode == "card" && currentGreeting != null ->
            "卡片开场 · 开场 ${currentGreeting.index + 1} · 身份：${personaSummary(selectedPersonaId, personas, newPersonaName)}"
        mode == "scene" && currentScene != null ->
            "场景开场 · ${currentScene.title} · ${levelLabel(currentScene.level)} · 身份：${personaSummary(selectedPersonaId, personas, newPersonaName)}"
        else -> t("还没有可选的开场")
    }

    Column(Modifier.fillMaxSize()) {
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp),
        ) {
            ScreenHeader(t("小剧场"), "和${character.name}共同演出，日常之外的一个场景", onBack)
            if (starting) LoadingRow("${character.pronoun}在入戏…")
            else if (loadingScenes) LoadingRow(t("正在翻场景单…"))

            activeSession?.let { active ->
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                        .background(Palette.AccentSoft)
                        .clickable(enabled = !starting) { onResume() }
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            t("还没演完 · ${active.title.ifBlank { t("小剧场") }}"),
                            style = MaterialTheme.typography.bodyLarge, color = Palette.Ink,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            t(
                                "分寸 · ${levelLabel(active.level)}" +
                                    if (active.personaName.isNotBlank()) " · 我是${active.personaName}" else ""
                            ),
                            style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                        )
                    }
                    Text(t("继续这一个场景 ›"), color = Palette.Accent)
                }
                Spacer(Modifier.height(14.dp))
            }

            Text(t("第一步 · 怎么开场"), style = MaterialTheme.typography.labelMedium, color = Palette.Muted)
            Spacer(Modifier.height(8.dp))
            // 两卡等高（IntrinsicSize.Max + fillMaxHeight），条数另起一行，
            // 不再因换行把卡片撑得一高一低错位。
            Row(
                Modifier.height(IntrinsicSize.Max),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                ModeCard(
                    title = t("卡片开场"),
                    hint = t("角色卡自带的开场白"),
                    count = "${greetings.size} 条开场",
                    selected = mode == "card",
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                ) { mode = "card" }
                ModeCard(
                    title = t("场景开场"),
                    hint = t("挑一个场景现编"),
                    count = "${stageScenes.size} 个场景",
                    selected = mode == "scene",
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                ) { mode = "scene" }
            }
            Spacer(Modifier.height(14.dp))

            when (mode) {
                null -> Box(
                    Modifier.fillMaxWidth().heightIn(min = 150.dp)
                        .clip(RoundedCornerShape(18.dp)).background(Palette.Card)
                        .padding(20.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        t("选上面一种开场方式，这里会弹出可以左右滑的卡片。"),
                        style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
                    )
                }
                "card" -> GreetingPager(
                    greetings = greetings,
                    greetingIndex = greetingIndex,
                    onSelectGreeting = onSelectGreeting,
                    onAddGreeting = onAddGreeting,
                    onEditGreeting = onEditGreeting,
                    onDeleteGreeting = onDeleteGreeting,
                )
                else -> ScenePager(
                    scenes = stageScenes,
                    page = scenePage,
                    onPageChange = { scenePage = it },
                    onAddScene = { addingScene = true },
                    onEditScene = { editingScene = it },
                    onDeleteScene = { sceneToDelete = it },
                )
            }

            if (serialProgress.isNotEmpty()) {
                Spacer(Modifier.height(16.dp))
                SerialProgressSection(serialProgress)
            }
            Spacer(Modifier.height(16.dp))
            Text(t("这场你是谁"), style = MaterialTheme.typography.labelMedium, color = Palette.Muted)
            Spacer(Modifier.height(8.dp))
            PersonaChips(
                // 三类身份：我自己 / 我的身份（绑定当前角色+未绑定，下拉选；
                // 绑定其他角色的不显示）/ 临时身份（只用这一场）。
                personas = personas.filter {
                    it.boundCharacterId == 0L || it.boundCharacterId == character.id
                },
                characterId = character.id,
                selectedId = selectedPersonaId,
                onSelect = onSelectPersona,
            )
            if (selectedPersonaId == -1L) {
                LabeledField(t("名字"), newPersonaName, onNewPersonaNameChange, t("比如：陈主管"))
                LabeledField(
                    t("一句话身份（选填）"), newPersonaDesc, onNewPersonaDescChange,
                    t("比如：对方的部门主管"), singleLine = false, minLines = 2,
                )
                Text(
                    t("临时身份只用这一场，演完不保留、不进身份列表。长期身份在「我」页用户信息里管理。"),
                    style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                )
            }
            Spacer(Modifier.height(16.dp))
        }

        Column(
            Modifier.fillMaxWidth().background(Palette.Card)
                .navigationBarsPadding().padding(horizontal = 20.dp, vertical = 12.dp),
        ) {
            Text(
                t(summary), style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(8.dp))
            Button(
                onClick = {
                    when (mode) {
                        "card" -> cardScene?.let(onStart)
                        "scene" -> currentScene?.let(onStart)
                    }
                },
                enabled = startEnabled,
                modifier = Modifier.fillMaxWidth().height(52.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Palette.Accent),
            ) { Text(if (starting) t("正在入戏…") else t("开始演出")) }
        }
    }

    if (addingScene || editingScene != null) {
        SceneEditorDialog(
            initial = editingScene,
            theaterLevelAvailable = theaterLevelAvailable,
            onDismiss = { addingScene = false; editingScene = null },
            onSave = { title, subtitle, prompt, level ->
                onSaveScene(editingScene?.id ?: "", title, subtitle, prompt, level)
                addingScene = false
                editingScene = null
            },
        )
    }
    sceneToDelete?.let { scene ->
        ConfirmDialog(
            title = t("删除这一个场景？"),
            text = when (scene.source) {
                "user" -> "「${scene.title}」是你自建的场景，删掉就没了，不能恢复。"
                "plugin" -> "「${scene.title}」来自插件，删掉后不再出现，不能恢复；插件包本身不动。"
                else -> "「${scene.title}」将从场景单里移除，删了就没了，不能恢复。"
            },
            confirmLabel = t("删除"),
            danger = true,
            onDismiss = { sceneToDelete = null },
            onConfirm = { sceneToDelete = null; onDeleteScene(scene) },
        )
    }
}

private fun personaSummary(
    selectedId: Long,
    personas: List<TheaterPersona>,
    newName: String,
): String = when {
    selectedId == -1L -> newName.ifBlank { t("临时身份") }
    selectedId > 0 -> personas.firstOrNull { it.id == selectedId }?.name ?: t("我自己")
    else -> t("我自己")
}

@Composable
private fun ModeCard(
    title: String,
    hint: String,
    count: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Column(
        modifier.clip(RoundedCornerShape(18.dp))
            .background(if (selected) Palette.AccentSoft else Palette.Card)
            .clickable { onClick() }
            .padding(16.dp),
    ) {
        Text(
            t(title), style = MaterialTheme.typography.titleMedium,
            color = if (selected) Palette.Accent else Palette.Ink,
        )
        Spacer(Modifier.height(4.dp))
        Text(t(hint), style = MaterialTheme.typography.bodySmall, color = Palette.Muted, maxLines = 1)
        Spacer(Modifier.height(2.dp))
        Text(t(count), style = MaterialTheme.typography.bodySmall, color = Palette.Muted, maxLines = 1)
        Spacer(Modifier.height(6.dp))
        Text(if (selected) t("● 已选") else t("○ 点选"), color = Palette.Accent,
            style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun GreetingPager(
    greetings: List<TheaterGreeting>,
    greetingIndex: Int,
    onSelectGreeting: (Int) -> Unit,
    onAddGreeting: () -> Unit,
    onEditGreeting: (Int) -> Unit,
    onDeleteGreeting: (Int) -> Unit,
) {
    if (greetings.isEmpty()) {
        PaperCard {
            Text(t("还没有卡片开场"), style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(6.dp))
            Text(
                t("这个角色还没有开场白，可以新增一条，或者改用场景开场。"),
                style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
            )
            Spacer(Modifier.height(10.dp))
            OutlinedButton(onClick = onAddGreeting) { Text(t("＋ 新增开场")) }
        }
        return
    }
    val initial = greetings.indexOfFirst { it.index == greetingIndex }.coerceAtLeast(0)
    val pager = rememberPagerState(initialPage = initial, pageCount = { greetings.size })
    LaunchedEffect(pager.currentPage) {
        greetings.getOrNull(pager.currentPage)?.let { onSelectGreeting(it.index) }
    }
    HorizontalPager(
        state = pager,
        contentPadding = PaddingValues(horizontal = 28.dp),
        pageSpacing = 12.dp,
        modifier = Modifier.fillMaxWidth(),
    ) { page ->
        val g = greetings[page]
        Column(
            Modifier.fillMaxWidth().heightIn(min = 150.dp)
                .alpha(if (g.locked) 0.55f else 1f)
                .clip(RoundedCornerShape(18.dp)).background(Palette.Card)
                .padding(18.dp),
        ) {
            Text(
                if (g.index == 0) t("开场 1 · 主开场") else t("开场 ${g.index + 1}"),
                style = MaterialTheme.typography.titleMedium, color = Palette.Ink,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                if (g.locked) t(LOCKED_GREETING_PREVIEW) else g.preview.ifBlank { t("从这个开场演起") },
                style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
                maxLines = 4, overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(10.dp))
            Row {
                TextButton(onClick = { onEditGreeting(g.index) }) { Text(t("编辑")) }
                TextButton(onClick = { onDeleteGreeting(g.index) }) {
                    Text(t("删除"), color = Palette.Danger)
                }
            }
        }
    }
    PagerFooter(
        current = pager.currentPage + 1, total = greetings.size, addLabel = t("＋ 新增开场"),
        onAdd = onAddGreeting,
    )
}

@Composable
private fun ScenePager(
    scenes: List<TheaterScene>,
    page: Int,
    onPageChange: (Int) -> Unit,
    onAddScene: () -> Unit,
    onEditScene: (TheaterScene) -> Unit,
    onDeleteScene: (TheaterScene) -> Unit,
) {
    if (scenes.isEmpty()) {
        PaperCard {
            Text(t("还没有场景"), style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(6.dp))
            Text(
                t("可以自己新增一个场景，写好场景设定就能开演。"),
                style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
            )
            Spacer(Modifier.height(10.dp))
            OutlinedButton(onClick = onAddScene) { Text(t("＋ 新增场景")) }
        }
        return
    }
    val pager = rememberPagerState(
        initialPage = page.coerceIn(0, scenes.size - 1),
        pageCount = { scenes.size },
    )
    LaunchedEffect(pager.currentPage) { onPageChange(pager.currentPage) }
    HorizontalPager(
        state = pager,
        contentPadding = PaddingValues(horizontal = 28.dp),
        pageSpacing = 12.dp,
        modifier = Modifier.fillMaxWidth(),
    ) { index ->
        val scene = scenes[index]
        val editable = scene.source in listOf("preset", "user", "plugin")
        Column(
            Modifier.fillMaxWidth().heightIn(min = 150.dp)
                .alpha(if (scene.locked) 0.55f else 1f)
                .clip(RoundedCornerShape(18.dp)).background(Palette.Card)
                .padding(18.dp),
        ) {
            // 场景图（zip 附件）：选场景卡先看一眼这一个场景的样子。
            PluginSceneImage(
                pluginId = scene.pluginId,
                imagePath = scene.imagePath,
                modifier = Modifier.fillMaxWidth().height(110.dp)
                    .clip(RoundedCornerShape(12.dp)),
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    scene.title, style = MaterialTheme.typography.titleMedium,
                    color = Palette.Ink, modifier = Modifier.weight(1f),
                )
                Text(
                    t(
                        levelLabel(scene.level) +
                            if (scene.chapter > 0) " · 第${scene.chapter}章" else "" +
                            if (scene.completed) " · 已完成" else ""
                    ),
                    color = Palette.Accent,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(
                scene.subtitle.ifBlank { t("从这一个场景演起") },
                style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
                maxLines = 3, overflow = TextOverflow.Ellipsis,
            )
            if (scene.goal.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    t("目标：${scene.goal}"),
                    style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            }
            if (scene.locked && scene.lockReason.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                Text(t(scene.lockReason), style = MaterialTheme.typography.bodySmall, color = Palette.Danger)
            }
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    when (scene.source) {
                        "user" -> t("自建")
                        "plugin" -> t("插件")
                        "card" -> t("卡片")
                        else -> t("预设")
                    },
                    style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                    modifier = Modifier.weight(1f),
                )
                if (editable) {
                    TextButton(onClick = { onEditScene(scene) }) { Text(t("编辑")) }
                    TextButton(onClick = { onDeleteScene(scene) }) {
                        Text(t("删除"), color = Palette.Danger)
                    }
                }
            }
        }
    }
    PagerFooter(
        current = pager.currentPage + 1, total = scenes.size, addLabel = t("＋ 新增场景"),
        onAdd = onAddScene,
    )
}

@Composable
private fun PagerFooter(current: Int, total: Int, addLabel: String, onAdd: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(top = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(t("‹ 左右滑 ›"), style = MaterialTheme.typography.bodySmall, color = Palette.Muted)
        Spacer(Modifier.width(10.dp))
        Text("$current / $total", style = MaterialTheme.typography.bodySmall, color = Palette.Muted)
        Spacer(Modifier.weight(1f))
        TextButton(onClick = onAdd) { Text(t(addLabel)) }
    }
}

@Composable
private fun PersonaChips(
    personas: List<TheaterPersona>,
    characterId: Long,
    selectedId: Long,
    onSelect: (Long) -> Unit,
) {
    var dropdownOpen by remember { mutableStateOf(false) }
    val selected = personas.firstOrNull { it.id == selectedId }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        PersonaChipRow(t("我自己"), selectedId == 0L, null) { onSelect(0L) }
        // 我的身份：下拉菜单一行，身份再多不撑长页面。
        Box {
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                    .background(if (selected != null) Palette.AccentSoft else Palette.Card)
                    .clickable { dropdownOpen = true }
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        selected?.name ?: t("我的身份"),
                        style = MaterialTheme.typography.bodyLarge, color = Palette.Ink,
                    )
                    Text(
                        when {
                            selected == null -> t("点开选择（绑定当前角色的会默认选中）")
                            selected.boundCharacterId == characterId -> t("已绑定当前角色")
                            else -> t("未绑定")
                        },
                        style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
                Text("▾", color = Palette.Accent)
            }
            androidx.compose.material3.DropdownMenu(
                expanded = dropdownOpen,
                onDismissRequest = { dropdownOpen = false },
                modifier = Modifier.heightIn(max = 320.dp),
            ) {
                if (personas.isEmpty()) {
                    androidx.compose.material3.DropdownMenuItem(
                        text = { Text(t("还没有身份，去「我」页添加")) },
                        onClick = { dropdownOpen = false },
                    )
                }
                personas.forEach { persona ->
                    androidx.compose.material3.DropdownMenuItem(
                        text = {
                            Column {
                                Text(persona.name)
                                Text(
                                    when {
                                        persona.boundCharacterId == characterId -> t("已绑定当前角色")
                                        persona.description.isNotBlank() -> persona.description
                                        else -> t("未绑定")
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Palette.Muted,
                                )
                            }
                        },
                        onClick = { dropdownOpen = false; onSelect(persona.id) },
                    )
                }
            }
        }
        PersonaChipRow(t("＋ 临时身份（只用这一场）"), selectedId == -1L, null) { onSelect(-1L) }
    }
}

@Composable
private fun PersonaChipRow(
    title: String,
    selected: Boolean,
    persona: TheaterPersona?,
    onClick: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
            .background(if (selected) Palette.AccentSoft else Palette.Card)
            .clickable { onClick() }
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(t(title), style = MaterialTheme.typography.bodyLarge, color = Palette.Ink)
            if (persona != null && persona.description.isNotBlank()) {
                Text(
                    persona.description, style = MaterialTheme.typography.bodySmall,
                    color = Palette.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Text(if (selected) "●" else "○", color = Palette.Accent)
    }
}

/** 新增/编辑一个场景（0.1.8）：场景名、介绍、分寸三档（选中才显示说明）、场景设定。 */
@Composable
private fun SceneEditorDialog(
    initial: TheaterScene?,
    theaterLevelAvailable: Boolean,
    onDismiss: () -> Unit,
    onSave: (title: String, subtitle: String, prompt: String, level: String) -> Unit,
) {
    var title by remember(initial?.id) { mutableStateOf(initial?.title ?: "") }
    var subtitle by remember(initial?.id) { mutableStateOf(initial?.subtitle ?: "") }
    var prompt by remember(initial?.id) { mutableStateOf(initial?.prompt ?: "") }
    var level by remember(initial?.id) { mutableStateOf(initial?.level ?: "L0") }
    var error by remember { mutableStateOf<String?>(null) }
    val levelOptions = buildList {
        add("L0" to t("日常"))
        add("L1" to t("暧昧"))
        if (theaterLevelAvailable || level == "L2") add("L2" to t("只在剧场"))
    }
    ThemedDialog(
        title = if (initial == null) t("新增一个场景") else t("编辑这一个场景"),
        onDismiss = onDismiss,
        content = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            if (initial?.source == "plugin") {
                Text(
                    t("这是扩展包场景：保存后会存成你的版本并隐藏插件原场景，插件包本身不动；") +
                        t("以后卸载插件，你的版本还在。删掉你的版本，原场景也不会恢复。"),
                    style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                )
            } else if (initial != null && initial.source == "preset") {
                Text(
                    t("这是预设场景：保存后会存成你的版本，原预设场景不再出现。"),
                    style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                )
            }
            LabeledField(t("场景名"), title, { title = it }, t("比如：雨夜便利店"))
            LabeledField(t("介绍（一句话）"), subtitle, { subtitle = it }, t("比如：躲雨时撞见对方"))
            Spacer(Modifier.height(8.dp))
            Text(t("分寸"), style = MaterialTheme.typography.labelMedium, color = Palette.Muted)
            Spacer(Modifier.height(6.dp))
            ChoiceChips(levelOptions.map { it.second }, levelLabel(level)) { choice ->
                level = levelOptions.firstOrNull { it.second == choice }?.first ?: "L0"
            }
            Spacer(Modifier.height(6.dp))
            Text(
                when (level) {
                    "L1" -> t("暧昧：心动和试探可以多一点，分寸跟着你们的关系走。")
                    "L2" -> t("只在剧场：这一个场景的分寸只在小剧场里，日常不受影响。")
                    else -> t("日常：轻松日常向，和平时聊天一样的分寸。")
                },
                style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
            )
            LabeledField(
                t("场景设定"), prompt, { prompt = it },
                t("写清地点、时间、你们为什么在这里、这一个场景想演什么"),
                singleLine = false, minLines = 4,
            )
            error?.let {
                Text(t(it), style = MaterialTheme.typography.bodySmall, color = Palette.Danger)
            }
        }
        },
        buttons = {
            DialogButtons(
                confirmLabel = t("保存"),
                onDismiss = onDismiss,
                onConfirm = {
                    error = when {
                        title.isBlank() -> t("先给这一个场景起个名字。")
                        prompt.isBlank() -> t("场景设定还没写，写一句场景才能开始。")
                        else -> null
                    }
                    if (error == null) {
                        onSave(title.trim(), subtitle.trim(), prompt.trim(), level)
                    }
                },
            )
        },
    )
}
