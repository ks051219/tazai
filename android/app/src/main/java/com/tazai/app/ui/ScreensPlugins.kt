package com.tazai.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.tazai.app.data.Api
import com.tazai.app.data.InstalledPluginInfo
import com.tazai.app.data.PluginInstruction
import com.tazai.app.data.PluginPreview
import com.tazai.app.data.friendlyError
import com.tazai.app.data.PluginZip
import com.tazai.app.data.pluginCountsText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

private const val MAX_PLUGIN_BYTES = 16 * 1024 * 1024

/**
 * 插件管理（plugin 分支地基批）：数据包插件，不带可执行代码。
 * 导入先预览确认，指令类（词包）默认不生效、勾选才开；
 * 卸载删除包带进来的全部内容，不动用户自建与角色卡内容。
 */
@Composable
fun PluginsScreen(
    onBack: () -> Unit,
    showMessage: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var plugins by remember { mutableStateOf<List<InstalledPluginInfo>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var pendingPackage by remember { mutableStateOf<JSONObject?>(null) }
    var pendingAttachments by remember { mutableStateOf<org.json.JSONArray?>(null) }
    var pendingIgnored by remember { mutableStateOf(0) }
    var preview by remember { mutableStateOf<PluginPreview?>(null) }
    var uninstallTarget by remember { mutableStateOf<InstalledPluginInfo?>(null) }
    var expandedId by remember { mutableStateOf<String?>(null) }

    fun reload() {
        scope.launch {
            runCatching { Api.plugins() }
                .onSuccess {
                    plugins = it
                    loadError = null
                }
                .onFailure {
                    val message = friendlyError(it, "插件列表加载失败。")
                    if (plugins.isEmpty()) loadError = message else showMessage(message)
                }
            loading = false
        }
    }

    LaunchedEffect(Unit) { reload() }

    val importPicker = rememberSafeFilePicker(showMessage, PLUGIN_PICKER_MIME_TYPES) { uri ->
        if (busy) return@rememberSafeFilePicker
        busy = true
        scope.launch {
            runCatching {
                // 先按字节读入（上限 40MB）：zip 容器走解包，JSON 走原路。
                val bytes = withContext(Dispatchers.IO) {
                    val stream = context.contentResolver.openInputStream(uri)
                        ?: throw IllegalArgumentException("这个文件打不开，请确认选对了文件。")
                    stream.use { input ->
                        val out = java.io.ByteArrayOutputStream()
                        val buf = ByteArray(8192)
                        var total = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            total += n
                            if (total > 40L * 1024 * 1024) {
                                throw IllegalArgumentException(
                                    "这个插件包太大了（超过 40MB），请确认选对了文件。"
                                )
                            }
                            out.write(buf, 0, n)
                        }
                        out.toByteArray()
                    }
                }
                if (PluginZip.isZipMagic(bytes.copyOf(minOf(4, bytes.size)))) {
                    val zip = withContext(Dispatchers.IO) {
                        PluginZip.read(java.io.ByteArrayInputStream(bytes))
                    }
                    val parsed = withContext(Dispatchers.IO) {
                        runCatching { JSONObject(zip.pluginJson.trim().trimStart('\uFEFF')) }
                            .getOrElse {
                                throw IllegalArgumentException(
                                    "这个 zip 里的 plugin.json 读不出来，请确认是《TA在》插件包。"
                                )
                            }
                    }
                    Triple(parsed, zip.attachmentsJson(), zip.ignoredCount) to
                        Api.pluginPreview(parsed, zip.attachmentsJson())
                } else {
                    if (bytes.size > MAX_PLUGIN_BYTES) {
                        throw IllegalArgumentException(
                            "这个插件包太大了（超过 16MB），请确认选对了文件。"
                        )
                    }
                    val text = bytes.toString(Charsets.UTF_8)
                    val parsed = withContext(Dispatchers.IO) {
                        runCatching { JSONObject(text.trim().trimStart('\uFEFF')) }
                            .getOrElse {
                                throw IllegalArgumentException(
                                    "这个文件读不出来，请确认是《TA在》插件包 JSON 或 zip。"
                                )
                            }
                    }
                    Triple(parsed, null as org.json.JSONArray?, 0) to Api.pluginPreview(parsed)
                }
            }.onSuccess { (triple, pv) ->
                pendingPackage = triple.first
                pendingAttachments = triple.second
                pendingIgnored = triple.third
                preview = pv
            }.onFailure {
                showMessage(friendlyError(it, "插件包读不出来。"))
            }
            busy = false
        }
    }

    var exportText by remember { mutableStateOf<String?>(null) }
    val exportCreator = rememberSafeFileCreator(
        showMessage,
        onCreated = { uri ->
            val text = exportText
            exportText = null
            if (text != null) {
                scope.launch {
                    runCatching { writeUriTextSafely(context, uri, text) }
                        .onSuccess { showMessage("插件包已导出，可以分享给别人导入。") }
                        .onFailure { showMessage(friendlyError(it, "导出失败。")) }
                }
            }
        },
        onCancelled = { exportText = null },
    )

    LazyColumn(
        Modifier.fillMaxSize().padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            ScreenHeader("插件", "数据包插件：幕、世界书、词包、模板", onBack)
            PaperCard {
                Text("插件是什么", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))
                Text(
                    "插件是一个数据包文件（JSON，或带场景图的 zip），里面可以装剧场幕、世界书、词包、性格模板和状态字段模板，" +
                        "不带任何可执行代码。导入前会先给你看包里有什么；词包这类指令内容默认不生效，" +
                        "你勾选了才开。卸载会删掉这个包带进来的全部内容（含场景图和连载进度），你自己建的和角色卡的内容不受影响。",
                    style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
                )
                Spacer(Modifier.height(14.dp))
                Button(
                    onClick = { if (!busy) importPicker() },
                    enabled = !busy,
                    colors = ButtonDefaults.buttonColors(containerColor = Palette.Accent),
                ) { Text(if (busy) "正在读取…" else "导入插件包") }
            }
        }
        item { PluginPackEditor(showMessage) }
        when {
            loading -> item { LoadingRow("正在打开插件…") }
            loadError != null -> item {
                EmptyState("插件没加载出来", loadError ?: "")
                Spacer(Modifier.height(10.dp))
                OutlinedButton(onClick = { loading = true; reload() }) { Text("再试一次") }
            }
            plugins.isEmpty() -> item {
                EmptyState("还没装插件", "导入一个插件包后，它的幕会出现在小剧场选幕页，世界书会参与对话。")
            }
            else -> items(plugins, key = { it.id }) { plugin ->
                PluginCard(
                    plugin = plugin,
                    expanded = expandedId == plugin.id,
                    busy = busy,
                    onToggleExpand = {
                        expandedId = if (expandedId == plugin.id) null else plugin.id
                    },
                    onCharacterToggle = { characterId, enabled ->
                        scope.launch {
                            runCatching {
                                Api.pluginSetCharacterEnabled(plugin.id, characterId, enabled)
                            }.onSuccess { reload() }
                                .onFailure { showMessage(friendlyError(it, "开关没改成。")) }
                        }
                    },
                    onInstructionToggle = { instructionId, enabled ->
                        val next = if (enabled) {
                            plugin.enabledInstructions + instructionId
                        } else {
                            plugin.enabledInstructions - instructionId
                        }
                        scope.launch {
                            runCatching { Api.pluginSetInstructions(plugin.id, next) }
                                .onSuccess { reload() }
                                .onFailure { showMessage(friendlyError(it, "词包开关没改成。")) }
                        }
                    },
                    onApplyStatusTemplate = { templateId, characterId ->
                        scope.launch {
                            runCatching {
                                Api.pluginApplyStatusTemplate(plugin.id, templateId, characterId)
                            }.onSuccess { (added, skipped) ->
                                showMessage(
                                    "已应用：新增 $added 个状态字段" +
                                        if (skipped > 0) "，同名跳过 $skipped 个。" else "。"
                                )
                            }.onFailure { showMessage(friendlyError(it, "应用失败。")) }
                        }
                    },
                    onExport = {
                        scope.launch {
                            runCatching { Api.pluginExport(plugin.id) }
                                .onSuccess { pkg ->
                                    exportText = pkg.toString(2)
                                    exportCreator("${plugin.name}-插件包.json")
                                }
                                .onFailure { showMessage(friendlyError(it, "导出失败。")) }
                        }
                    },
                    onUninstall = { uninstallTarget = plugin },
                )
            }
        }
        item { Spacer(Modifier.height(28.dp)) }
    }

    val pv = preview
    val pkg = pendingPackage
    if (pv != null && pkg != null) {
        PluginImportConfirmDialog(
            preview = pv,
            busy = busy,
            ignoredCount = pendingIgnored,
            onDismiss = {
                preview = null
                pendingPackage = null
                pendingAttachments = null
                pendingIgnored = 0
            },
            onConfirm = { enableIds ->
                busy = true
                scope.launch {
                    runCatching { Api.pluginInstall(pkg, enableIds, pendingAttachments) }
                        .onSuccess {
                            showMessage(
                                if (pv.alreadyInstalled) "插件已更新到 ${pv.version}。"
                                else "插件「${pv.name}」装好了。"
                            )
                            preview = null
                            pendingPackage = null
                            pendingAttachments = null
                            pendingIgnored = 0
                            expandedId = pv.id
                            reload()
                        }
                        .onFailure { showMessage(friendlyError(it, "安装失败，原有数据没动。")) }
                    busy = false
                }
            },
        )
    }

    uninstallTarget?.let { target ->
        ConfirmDialog(
            title = "卸载「${target.name}」？",
            text = "这个包带进来的幕、世界书、词包、模板、场景图附件和连载进度会被全部删除。" +
                "已经应用到角色身上的状态字段会保留（剧场级字段没装时不再显示）。" +
                "聊天和剧场记录不会删，你自己建的内容和角色卡内容不受影响。",
            confirmLabel = "卸载并删除",
            danger = true,
            onDismiss = { uninstallTarget = null },
            onConfirm = {
                uninstallTarget = null
                scope.launch {
                    runCatching { Api.pluginUninstall(target.id) }
                        .onSuccess {
                            showMessage("插件已卸载，它的数据已删除。")
                            reload()
                        }
                        .onFailure { showMessage(friendlyError(it, "卸载失败。")) }
                }
            },
        )
    }
}

@Composable
private fun PluginCard(
    plugin: InstalledPluginInfo,
    expanded: Boolean,
    busy: Boolean,
    onToggleExpand: () -> Unit,
    onCharacterToggle: (Long, Boolean) -> Unit,
    onInstructionToggle: (String, Boolean) -> Unit,
    onApplyStatusTemplate: (String, Long) -> Unit,
    onExport: () -> Unit,
    onUninstall: () -> Unit,
) {
    PaperCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    "${plugin.name}  ${plugin.version}",
                    style = MaterialTheme.typography.titleMedium,
                )
                val sub = listOf(plugin.author, plugin.description)
                    .filter { it.isNotBlank() }.joinToString(" · ")
                if (sub.isNotBlank()) {
                    Spacer(Modifier.height(3.dp))
                    Text(sub, style = MaterialTheme.typography.bodyMedium, color = Palette.Muted)
                }
                Spacer(Modifier.height(3.dp))
                Text(
                    pluginCountsText(
                        plugin.sceneCount, plugin.worldCount, plugin.packCount,
                        plugin.personalityCount, plugin.statusTemplateCount,
                    ) + if (plugin.attachmentCount > 0) {
                        " · 场景图 ${plugin.attachmentCount} 张"
                    } else {
                        ""
                    },
                    style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                )
            }
            TextButton(onClick = onToggleExpand) {
                Text(if (expanded) "收起" else "管理")
            }
        }
        if (expanded) {
            PluginCardDetail(
                plugin, busy, onCharacterToggle, onInstructionToggle,
                onApplyStatusTemplate, onExport, onUninstall,
            )
        }
    }
}

@Composable
private fun PluginCardDetail(
    plugin: InstalledPluginInfo,
    busy: Boolean,
    onCharacterToggle: (Long, Boolean) -> Unit,
    onInstructionToggle: (String, Boolean) -> Unit,
    onApplyStatusTemplate: (String, Long) -> Unit,
    onExport: () -> Unit,
    onUninstall: () -> Unit,
) {
    Spacer(Modifier.height(10.dp))
    if (plugin.instructions.isNotEmpty()) {
        Text("词包（指令内容）", style = MaterialTheme.typography.titleSmall)
        plugin.instructions.forEach { instruction ->
            SwitchRow(
                title = instruction.name,
                hint = instructionHint(instruction),
                checked = instruction.id in plugin.enabledInstructions,
                enabled = !busy,
            ) { enabled -> onInstructionToggle(instruction.id, enabled) }
        }
    }
    if (plugin.characters.isNotEmpty()) {
        Text("对哪些角色生效", style = MaterialTheme.typography.titleSmall)
        plugin.characters.forEach { character ->
            SwitchRow(
                title = character.name.ifBlank { "角色 ${character.characterId}" },
                hint = if (character.enabled) "幕和世界书对 TA 生效" else "已对 TA 关闭",
                checked = character.enabled,
                enabled = !busy,
            ) { enabled -> onCharacterToggle(character.characterId, enabled) }
        }
    }
    if (plugin.personalityTemplates.isNotEmpty()) {
        Spacer(Modifier.height(6.dp))
        Text("性格模板", style = MaterialTheme.typography.titleSmall)
        plugin.personalityTemplates.forEach { template ->
            Text(
                "· ${template.name}" +
                    if (template.detail.isNotBlank()) "：${template.detail}" else "",
                style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
            )
        }
        Text(
            "性格模板已存好，捏新角色时可以在顶部选用填充。",
            style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
        )
    }
    if (plugin.statusTemplates.isNotEmpty()) {
        Spacer(Modifier.height(6.dp))
        Text("状态字段模板", style = MaterialTheme.typography.titleSmall)
        plugin.statusTemplates.forEach { template ->
            StatusTemplateRow(plugin, template.id, template.name, template.detail, busy) {
                characterId -> onApplyStatusTemplate(template.id, characterId)
            }
        }
    }
    Spacer(Modifier.height(12.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedButton(onClick = onExport, enabled = !busy) { Text("导出分享") }
        OutlinedButton(onClick = onUninstall, enabled = !busy) {
            Text("卸载", color = Palette.Danger)
        }
    }
}

@Composable
private fun StatusTemplateRow(
    plugin: InstalledPluginInfo,
    templateId: String,
    name: String,
    detail: String,
    busy: Boolean,
    onApply: (Long) -> Unit,
) {
    var picking by remember(templateId) { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(name, style = MaterialTheme.typography.bodyLarge)
            if (detail.isNotBlank()) {
                Text(detail, style = MaterialTheme.typography.bodySmall, color = Palette.Muted)
            }
        }
        TextButton(onClick = { picking = true }, enabled = !busy) { Text("应用到角色") }
    }
    if (picking) {
        ThemedDialog(
            title = "把「$name」应用到谁？",
            onDismiss = { picking = false },
            content = {
                Column {
                    if (plugin.characters.isEmpty()) {
                        Text("还没有角色。", color = Palette.Muted)
                    }
                    plugin.characters.forEach { character ->
                        TextButton(onClick = {
                            picking = false
                            onApply(character.characterId)
                        }) {
                            Text(character.name.ifBlank { "角色 ${character.characterId}" })
                        }
                    }
                    Text(
                        "同名字段会跳过，不覆盖角色已有的值。应用后字段归角色自己，卸载插件不会删。",
                        style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                    )
                }
            },
            buttons = {
                DialogButtons(
                    confirmLabel = "知道了",
                    onDismiss = { picking = false },
                    onConfirm = { picking = false },
                )
            },
        )
    }
}

private fun instructionHint(instruction: PluginInstruction): String {
    val kind = if (instruction.kind == "instruction") "指令词包" else "文风词包"
    return "$kind · ${instruction.level}"
}

@Composable
private fun PluginImportConfirmDialog(
    preview: PluginPreview,
    busy: Boolean,
    ignoredCount: Int = 0,
    onDismiss: () -> Unit,
    onConfirm: (List<String>) -> Unit,
) {
    val checked = remember(preview.id) { mutableStateListOf<String>() }
    ThemedDialog(
        title = if (preview.alreadyInstalled) "更新插件「${preview.name}」？" else "安装插件「${preview.name}」？",
        onDismiss = onDismiss,
        content = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                val meta = listOf(
                    "版本 ${preview.version}",
                    preview.author.takeIf { it.isNotBlank() }?.let { "作者 $it" } ?: "",
                    if (preview.alreadyInstalled) "已装 ${preview.installedVersion}，安装将覆盖更新" else "",
                ).filter { it.isNotBlank() }.joinToString(" · ")
                Text(meta, style = MaterialTheme.typography.bodyMedium, color = Palette.Muted)
                if (preview.description.isNotBlank()) {
                    Spacer(Modifier.height(6.dp))
                    Text(preview.description, style = MaterialTheme.typography.bodyMedium)
                }
                Spacer(Modifier.height(10.dp))
                Text(
                    "包里有：" + pluginCountsText(
                        preview.sceneCount, preview.worldCount, preview.packCount,
                        preview.personalityCount, preview.statusTemplateCount,
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (preview.attachmentCount > 0) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "附件场景图 ${preview.attachmentCount} 张" +
                            "（共 ${preview.attachmentTotalBytes / 1024} KB），会存到本机。",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                if (ignoredCount > 0) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "zip 里有 $ignoredCount 个不是图片的文件，已忽略不导入。",
                        style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                    )
                }
                preview.warnings.forEach { warning ->
                    Spacer(Modifier.height(6.dp))
                    Text("⚠ $warning", style = MaterialTheme.typography.bodySmall, color = Palette.Danger)
                }
                if (preview.instructions.isNotEmpty()) {
                    Spacer(Modifier.height(14.dp))
                    Text("指令内容（词包）", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "词包会直接影响角色说话方式，默认不生效。你确认内容没问题再勾选开启，装好后也能在管理里改。",
                        style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                    )
                    preview.instructions.forEach { instruction ->
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(
                                checked = instruction.id in checked,
                                onCheckedChange = { on ->
                                    if (on) checked.add(instruction.id)
                                    else checked.remove(instruction.id)
                                },
                            )
                            Column(Modifier.weight(1f)) {
                                Text(instruction.name, style = MaterialTheme.typography.bodyLarge)
                                Text(
                                    instructionHint(instruction),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Palette.Muted,
                                )
                                if (instruction.preview.isNotBlank()) {
                                    Text(
                                        instruction.preview,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = Palette.Muted,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        buttons = {
            DialogButtons(
                confirmLabel = if (busy) "正在安装…" else if (preview.alreadyInstalled) "覆盖更新" else "安装",
                onDismiss = onDismiss,
                onConfirm = { onConfirm(checked.toList()) },
                confirmEnabled = !busy,
                dismissEnabled = !busy,
            )
        },
    )
}

/** 插件包词包编辑（原剧场级页挪来）：装了含剧场级内容插件时出现，
 * 与每角色剧场提示词共存、互不覆盖；勾选后按分级生效。 */
@Composable
private fun PluginPackEditor(showMessage: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    var installed by remember { mutableStateOf(false) }
    var promptPack by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        runCatching { Api.settings() }.onSuccess {
            installed = it.theaterLevelInstalled
            promptPack = it.promptPack
        }
    }
    if (!installed) return
    SectionTitle("插件包词包")
    PaperCard {
        Text(
            "来自已装插件包的剧场级词包，与角色资料页的剧场提示词共存、互不覆盖。" +
                "只在小剧场演出时生效，日常聊天永远不读。",
            style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
        )
        LabeledField(
            "词包内容", promptPack, { promptPack = it },
            "把剧场级词包内容粘在这里",
            singleLine = false, minLines = 5,
        )
        Spacer(Modifier.height(10.dp))
        Button(
            onClick = {
                scope.launch {
                    runCatching {
                        Api.putSettings(JSONObject().put("prompt_pack", promptPack))
                    }.onSuccess { promptPack = it.promptPack; showMessage("词包保存好了。") }
                        .onFailure { showMessage(friendlyError(it, "保存失败。")) }
                }
            },
            colors = ButtonDefaults.buttonColors(containerColor = Palette.Accent),
        ) { Text("保存词包") }
    }
}
