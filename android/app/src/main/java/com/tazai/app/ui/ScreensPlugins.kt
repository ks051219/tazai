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
import androidx.compose.foundation.horizontalScroll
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
import com.tazai.app.data.CharacterExtensionPreview
import com.tazai.app.data.PluginPreview
import com.tazai.app.data.friendlyError
import com.tazai.app.data.BundleZip
import com.tazai.app.data.PluginZip
import com.tazai.app.data.ScopeCharacter
import com.tazai.app.data.appliesToScopeLabel
import com.tazai.app.data.countsText
import com.tazai.app.data.inPluginCategory
import com.tazai.app.data.isSignatureMismatch
import com.tazai.app.data.isThemeOnly
import com.tazai.app.data.isThemeOnlyPreview
import com.tazai.app.data.pluginCountsText
import com.tazai.app.data.preselectedCharacterIds
import com.tazai.app.data.scopedPluginCharacters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

private const val MAX_PLUGIN_BYTES = 16 * 1024 * 1024

/**
 * 待确认的内容包导入：包说明 + 图片附件（attachments）+ MD 内容
 * 文件（markdown_files 文本数组），预览与安装送同一份；JSON 导入
 * 两者都为 null（不带），zip 导入为数组（可为空）。
 */
private data class PendingPluginImport(
    val packageJson: JSONObject?,
    val attachments: org.json.JSONArray?,
    val markdownFiles: org.json.JSONArray?,
    val ignoredCount: Int,
    val markdownCount: Int,
)

/**
 * 插件管理（plugin 分支地基批）：数据包插件，不带可执行代码。
 * 导入先预览确认，指令类（词包）默认不生效、勾选才开；
 * 卸载删除包带进来的全部内容，不动用户自建与角色卡内容。
 */
@Composable
fun PluginsScreen(
    section: String = "",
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
    var pendingMarkdownFiles by remember { mutableStateOf<org.json.JSONArray?>(null) }
    var pendingIgnored by remember { mutableStateOf(0) }
    var pendingMarkdown by remember { mutableStateOf(0) }
    var allCharacters by remember { mutableStateOf<List<ScopeCharacter>>(emptyList()) }
    // 签名对不上的提醒确认到哪个包（继续后才进导入确认页）。
    var mismatchAck by remember { mutableStateOf<String?>(null) }
    var preview by remember { mutableStateOf<PluginPreview?>(null) }
    var charPreview by remember { mutableStateOf<CharacterExtensionPreview?>(null) }
    var charBody by remember { mutableStateOf<JSONObject?>(null) }
    // 0.5.0 扩展合集：预览清单 → 逐个走单包确认 → 汇总。
    var bundlePreview by remember { mutableStateOf<BundleZip.Result?>(null) }
    var bundleName by remember { mutableStateOf("") }
    var bundleQueue by remember { mutableStateOf<List<BundleZip.SubPack>>(emptyList()) }
    var bundleCurrent by remember { mutableStateOf<BundleZip.SubPack?>(null) }
    var bundleResults by remember { mutableStateOf<List<String>>(emptyList()) }
    var bundleSummary by remember { mutableStateOf<List<String>?>(null) }
    fun bundleActive() = bundleCurrent != null || bundleQueue.isNotEmpty()
    var typeFilter by remember {
        mutableStateOf(
            when (section) {
                "story" -> "剧情"; "life" -> "生活"; "rule" -> "规则"
                "character" -> "角色"; "function" -> "功能"
                else -> "全部"
            }
        )
    }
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
                    val message = friendlyError(it, t("扩展包列表加载失败。"))
                    if (plugins.isEmpty()) loadError = message else showMessage(message)
                }
            loading = false
        }
    }

    LaunchedEffect(Unit) {
        reload()
        // 导入确认页「给谁用」的角色名单；拉不到不挡导入，
        // 预览自带名单时优先用预览的。
        runCatching { Api.characters() }.onSuccess { list ->
            allCharacters = list.map { ScopeCharacter(it.id, it.name) }
        }
    }

    // 单个包导入处理（单包与合集子包共用）：解包→后端预览→
    // 设置确认弹窗状态。失败抛错，调用方决定提示还是跳过。
    suspend fun processImportBytes(bytes: ByteArray) {
        if (PluginZip.isZipMagic(bytes.copyOf(minOf(4, bytes.size))) &&
            withContext(Dispatchers.IO) { PluginZip.hasCharacterPack(bytes) }
        ) {
            // 角色扩展：解包后后端校验指纹/格式，预览确认再入住。
            val char = withContext(Dispatchers.IO) {
                PluginZip.readCharacter(java.io.ByteArrayInputStream(bytes))
            }
            // bodyJson 已含 markdown_files（角色包 MD），预览与
            // 入住（复制同一份 body）都带上。
            val body = char.bodyJson()
            charBody = body
            charPreview = Api.characterExtensionPreview(body)
        } else if (PluginZip.isZipMagic(bytes.copyOf(minOf(4, bytes.size)))) {
            val zip = withContext(Dispatchers.IO) {
                PluginZip.read(java.io.ByteArrayInputStream(bytes))
            }
            val parsed = withContext(Dispatchers.IO) {
                runCatching { JSONObject(zip.pluginJson.trim().trimStart('\uFEFF')) }
                    .getOrElse {
                        throw IllegalArgumentException(
                            t("这个 zip 里的包说明读不出来，请确认是《朝守暮候》扩展包。") +
                                t("Markdown 内容包也要带 JSON 的包说明。")
                        )
                    }
            }
            val attachments = zip.attachmentsJson()
            val markdownFiles = zip.markdownFilesJson()
            pendingPackage = parsed
            pendingAttachments = attachments
            pendingMarkdownFiles = markdownFiles
            pendingIgnored = zip.ignoredCount
            pendingMarkdown = zip.markdownCount
            preview = Api.pluginPreview(parsed, attachments, markdownFiles)
        } else {
            if (bytes.size > MAX_PLUGIN_BYTES) {
                throw IllegalArgumentException(
                    t("这个插件包太大了（超过 16MB），请确认选对了文件。")
                )
            }
            val text = bytes.toString(Charsets.UTF_8)
            val parsed = withContext(Dispatchers.IO) {
                runCatching { JSONObject(text.trim().trimStart('\uFEFF')) }
                    .getOrElse {
                        throw IllegalArgumentException(
                            t("这个文件读不出来，请确认是《朝守暮候》扩展包 JSON 或 zip。") +
                                t("单个 Markdown 文件不能直接装，请选打包好的 zip") +
                                t("（里面带 JSON 包说明和 Markdown 内容）。")
                        )
                    }
            }
            pendingPackage = parsed
            pendingAttachments = null
            pendingMarkdownFiles = null
            pendingIgnored = 0
            pendingMarkdown = 0
            preview = Api.pluginPreview(parsed)
        }
    }

    // 合集逐个推进：记下上一个结果，取下一个子包走单包确认；
    // 预览/校验失败单个跳过继续，全部处理完出汇总。
    fun advanceBundle(resultLine: String?) {
        if (resultLine != null) bundleResults = bundleResults + resultLine
        bundleCurrent = null
        scope.launch {
            busy = true
            while (bundleQueue.isNotEmpty()) {
                val next = bundleQueue.first()
                bundleQueue = bundleQueue.drop(1)
                bundleCurrent = next
                val failure = runCatching { processImportBytes(next.bytes) }
                    .exceptionOrNull()
                if (failure == null) {
                    busy = false
                    return@launch
                }
                bundleResults = bundleResults +
                    t("✗ 「${next.name}」跳过：") +
                    friendlyError(failure, t("这个子包读不出来。"))
                bundleCurrent = null
            }
            busy = false
            bundleSummary = bundleResults
            reload()
            scope.launch { ThemeStore.refresh(context) }
        }
    }

    val importPicker = rememberSafeFilePicker(showMessage, PLUGIN_PICKER_MIME_TYPES) { uri ->
        if (busy) return@rememberSafeFilePicker
        busy = true
        scope.launch {
            runCatching {
                // 先按字节读入（上限 40MB）：zip 容器走解包，JSON 走原路。
                val bytes = withContext(Dispatchers.IO) {
                    val stream = context.contentResolver.openInputStream(uri)
                        ?: throw IllegalArgumentException(t("这个文件打不开，请确认选对了文件。"))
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
                                    t("这个插件包太大了（超过 40MB），请确认选对了文件。")
                                )
                            }
                            out.write(buf, 0, n)
                        }
                        out.toByteArray()
                    }
                }
                // 0.5.0 扩展合集：先拆清单预览，勾选后逐个确认。
                if (withContext(Dispatchers.IO) { BundleZip.isBundle(bytes) }) {
                    bundlePreview = withContext(Dispatchers.IO) { BundleZip.read(bytes) }
                } else {
                    processImportBytes(bytes)
                }
            }.onFailure {
                showMessage(friendlyError(it, t("扩展包读不出来。")))
            }
            busy = false
        }
    }

    // 0.1.14：从「我」页点「导入扩展包」直达文件选择，不停留在页面顶部。
    LaunchedEffect(section) {
        if (section == "import") importPicker()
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
                        .onSuccess { showMessage(t("插件包已导出，可以分享给别人导入。")) }
                        .onFailure { showMessage(friendlyError(it, t("导出失败。"))) }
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
            ScreenHeader(t("已导入的扩展包"), t("按类切换查看；点「导入」选文件添加新包"), onBack)
            SettingsSectionCard(
                t("导入新包"), t("直接选文件；导入前会先校验，校验不过不会改动现有数据"),
                highlighted = section == "import",
            ) {
                Text(t("扩展包是什么"), style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))
                Text(
                    t("扩展包分四类：角色扩展（导入后一位新 TA 入住，不覆盖已养成的 TA）、剧情扩展（剧场场景与连载）、") +
                        t("生活扩展（世界书、生活事件与模板）、功能扩展；规则包单独一类。都不带可执行代码，") +
                        t("内容也可以是 Markdown 文档（打包在 zip 里，包说明仍是 JSON）。导入前先给你看包里有什么、") +
                        t("给谁用，你确认了才装；指令类内容默认不生效，你勾选了才开。") +
                        t("一个 zip 装多个扩展的合集包也能直接选，会逐个确认每个包给谁用，坏的单个跳过。") +
                        t("角色扩展入住后不在下面列表里，") +
                        t("删 TA 走角色自己的删除；其他扩展卸载会删掉包带进来的全部内容，你自己建的和角色卡的内容不受影响。"),
                    style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
                )
                Spacer(Modifier.height(14.dp))
                Button(
                    onClick = { if (!busy) importPicker() },
                    enabled = !busy,
                    colors = ButtonDefaults.buttonColors(containerColor = Palette.Accent),
                ) { Text(if (busy) t("正在读取…") else t("导入扩展包")) }
            }
        }
        item {
            Row(
                Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                listOf("全部", "剧情", "生活", "规则", "角色", "功能").forEach { t ->
                    val selected = typeFilter == t
                    val count = if (t == "角色") 0
                    else plugins.count { it.inPluginCategory(t) }
                    if (selected) {
                        Button(
                            onClick = { typeFilter = t },
                            colors = ButtonDefaults.buttonColors(containerColor = Palette.Accent),
                        ) { Text("${LangStore.translate(t)} $count") }
                    } else {
                        OutlinedButton(onClick = { typeFilter = t }) { Text("${LangStore.translate(t)} $count") }
                    }
                }
            }
            Text(
                t("角色扩展入住后就是一位 TA，在手账里管理，不出现在这里。"),
                style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
            )
        }
        item { PluginPackEditor(showMessage) }
        when {
            loading -> item { LoadingRow(t("正在打开扩展包…")) }
            loadError != null -> item {
                EmptyState(t("扩展包没加载出来"), loadError ?: "")
                Spacer(Modifier.height(10.dp))
                OutlinedButton(onClick = { loading = true; reload() }) { Text(t("再试一次")) }
            }
            typeFilter == "角色" -> item {
                SettingsSectionCard(
                    t("角色扩展"), t("导入后会创建一个新的 TA，不会覆盖已经在生活的 TA"),
                    highlighted = section == "character",
                ) {
                    Text(
                        t("还没有角色扩展包待导入。角色扩展入住后就是一位 TA，") +
                            t("在手账里管理，不出现在这里；点上方「导入扩展包」选角色包文件入住。"),
                        style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
                    )
                }
            }
            plugins.isEmpty() -> item {
                EmptyState(t("还没装扩展包"), t("导入剧情或生活扩展后，它的场景会出现在小剧场选场景页，世界书会参与对话；角色扩展导入后直接入住成新 TA。"))
            }
            plugins.none { it.inPluginCategory(typeFilter) } -> item {
                EmptyState(
                    t("这类还没装包"),
                    if (typeFilter == "规则") {
                        t("规则包装好后会出现在这里，和剧情、生活包分开管。")
                    } else {
                        t("点上方「导入扩展包」选文件添加。")
                    },
                )
            }
            else -> items(
                plugins.filter { it.inPluginCategory(typeFilter) },
                key = { it.id },
            ) { plugin ->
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
                                .onFailure { showMessage(friendlyError(it, t("开关没改成。"))) }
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
                                .onFailure { showMessage(friendlyError(it, t("词包开关没改成。"))) }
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
                            }.onFailure { showMessage(friendlyError(it, t("应用失败。"))) }
                        }
                    },
                    onExport = {
                        scope.launch {
                            runCatching { Api.pluginExport(plugin.id) }
                                .onSuccess { pkg ->
                                    exportText = pkg.toString(2)
                                    exportCreator("${plugin.name}-插件包.json")
                                }
                                .onFailure { showMessage(friendlyError(it, t("导出失败。"))) }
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
        val clearPreview = {
            preview = null
            pendingPackage = null
            pendingAttachments = null
            pendingMarkdownFiles = null
            pendingIgnored = 0
            pendingMarkdown = 0
            mismatchAck = null
        }
        // 合集中取消这个包 = 跳过它继续下一个，不整批放弃。
        val dismissPreview = {
            val wasBundle = bundleActive()
            val skippedName = bundleCurrent?.name ?: pv.name
            clearPreview()
            if (wasBundle) advanceBundle(t("✗ 「$skippedName」跳过：你取消了这个包。"))
        }
        if (isSignatureMismatch(pv.signatureStatus) &&
            mismatchAck != "plugin:" + pv.id
        ) {
            SignatureMismatchDialog(
                packageName = pv.name,
                onContinue = { mismatchAck = "plugin:" + pv.id },
                onCancel = dismissPreview,
            )
        } else {
            PluginImportConfirmDialog(
                preview = pv,
                busy = busy,
                ignoredCount = pendingIgnored,
                markdownCount = pendingMarkdown,
                characters = pv.scopeCharacters.ifEmpty { allCharacters },
                onDismiss = dismissPreview,
                onConfirm = { enableIds, enabledCharacterIds ->
                    busy = true
                    scope.launch {
                        runCatching {
                            Api.pluginInstall(
                                pkg, enableIds, pendingAttachments,
                                pendingMarkdownFiles, enabledCharacterIds,
                            )
                        }
                            .onSuccess {
                                showMessage(
                                    when {
                                        enabledCharacterIds.isEmpty() &&
                                            !pv.isThemeOnlyPreview() ->
                                            "「${pv.name}」装好了，还没给任何 TA 打开，" +
                                                t("去下面管理里开。")
                                        pv.alreadyInstalled ->
                                            "插件已更新到 ${pv.version}。"
                                        else -> "插件「${pv.name}」装好了。"
                                    }
                                )
                                val wasBundle = bundleActive()
                                clearPreview()
                                expandedId = pv.id
                                reload()
                                scope.launch { ThemeStore.refresh(context) }
                                if (wasBundle) {
                                    advanceBundle(t("✓ 「${pv.name}」装好了。"))
                                }
                            }
                            .onFailure {
                                showMessage(friendlyError(it, t("安装失败，原有数据没动。")))
                                // 合集中安装失败单个跳过，不挡后面的包。
                                if (bundleActive()) {
                                    val failedName = bundleCurrent?.name ?: pv.name
                                    clearPreview()
                                    advanceBundle(
                                        t("✗ 「$failedName」跳过：") +
                                            friendlyError(it, t("安装失败。"))
                                    )
                                }
                            }
                        busy = false
                    }
                },
            )
        }
    }

    val cp = charPreview
    val cb = charBody
    if (cp != null && cb != null &&
        isSignatureMismatch(cp.signatureStatus) &&
        mismatchAck != "character:" + cp.name
    ) {
        SignatureMismatchDialog(
            packageName = cp.name,
            onContinue = { mismatchAck = "character:" + cp.name },
            onCancel = {
                val wasBundle = bundleActive()
                val skippedName = bundleCurrent?.name ?: cp.name
                charPreview = null; charBody = null; mismatchAck = null
                if (wasBundle) advanceBundle(t("✗ 「$skippedName」跳过：你取消了这个包。"))
            },
        )
    } else if (cp != null && cb != null) {
        CharacterExtensionConfirmDialog(
            preview = cp,
            busy = busy,
            onDismiss = {
                val wasBundle = bundleActive()
                val skippedName = bundleCurrent?.name ?: cp.name
                charPreview = null; charBody = null; mismatchAck = null
                if (wasBundle) advanceBundle(t("✗ 「$skippedName」跳过：你取消了这个包。"))
            },
            onConfirm = { relationship, gender, enableRules, enableStatus, enableRegex,
                          mode, modeSwitches ->
                busy = true
                scope.launch {
                    val body = JSONObject(cb.toString())
                        .put("relationship", relationship)
                        // 0.1.18：入住确认的性别（包里判不出时用户选的）随入住上送。
                        .put("gender", gender)
                        .put("enable_theater_rules", enableRules)
                        .put("enable_status_fields", enableStatus)
                        .put("enable_regex_rules", enableRegex)
                        .put("mode", com.tazai.app.data.normalizeCharacterMode(mode))
                        .put("mode_switches", modeSwitches.toJson())
                    if (cp.addressTermSuggestion.isNotBlank()) {
                        body.put("address_term", cp.addressTermSuggestion)
                    }
                    cp.metDaysSuggestion?.let { body.put("met_days", it) }
                    runCatching { Api.characterExtensionInstall(body) }
                        .onSuccess {
                            showMessage("「${cp.name}」入住好了，去手账里看看 TA。")
                            val wasBundle = bundleActive()
                            charPreview = null
                            charBody = null
                            mismatchAck = null
                            if (wasBundle) advanceBundle(t("✓ 「${cp.name}」入住好了。"))
                        }
                        .onFailure {
                            showMessage(friendlyError(it, t("入住失败，原有数据没动。")))
                            if (bundleActive()) {
                                val failedName = bundleCurrent?.name ?: cp.name
                                charPreview = null
                                charBody = null
                                mismatchAck = null
                                advanceBundle(
                                    t("✗ 「$failedName」跳过：") +
                                        friendlyError(it, t("入住失败。"))
                                )
                            }
                        }
                    busy = false
                }
            },
        )
    }

    bundlePreview?.let { bundle ->
        BundleImportDialog(
            bundle = bundle,
            onDismiss = { bundlePreview = null },
            onStart = { selected ->
                bundlePreview = null
                bundleName = bundle.name
                bundleQueue = selected
                bundleResults = emptyList()
                advanceBundle(null)
            },
        )
    }

    bundleSummary?.let { results ->
        BundleSummaryDialog(
            bundleName = bundleName,
            results = results,
            onDismiss = { bundleSummary = null },
        )
    }

    uninstallTarget?.let { target ->
        ConfirmDialog(
            title = "卸载「${target.name}」？",
            text = t("这个包带进来的场景、世界书、词包、模板、场景图附件和连载进度会被全部删除。") +
                t("已经应用到角色身上的状态字段会保留（剧场级字段没装时不再显示）。") +
                t("聊天和剧场记录不会删，你自己建的内容和角色卡内容不受影响。"),
            confirmLabel = t("卸载并删除"),
            danger = true,
            onDismiss = { uninstallTarget = null },
            onConfirm = {
                uninstallTarget = null
                scope.launch {
                    runCatching { Api.pluginUninstall(target.id) }
                        .onSuccess {
                            showMessage(t("插件已卸载，它的数据已删除。"))
                            reload()
                            // 主题包被卸：正在用的主题自动退回暖纸/深茶墨。
                            scope.launch { ThemeStore.refresh(context) }
                        }
                        .onFailure { showMessage(friendlyError(it, t("卸载失败。"))) }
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
                Spacer(Modifier.height(3.dp))
                AuthorSignatureLine(plugin.author, plugin.signatureStatus)
                if (plugin.description.isNotBlank()) {
                    Spacer(Modifier.height(3.dp))
                    Text(
                        plugin.description,
                        style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
                    )
                }
                Spacer(Modifier.height(3.dp))
                Text(
                    t(appliesToScopeLabel(plugin.appliesTo)),
                    style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                )
                Spacer(Modifier.height(3.dp))
                Text(
                    t(
                        pluginCountsText(
                            plugin.sceneCount, plugin.worldCount, plugin.packCount,
                            plugin.personalityCount, plugin.statusTemplateCount,
                            plugin.lifeEventCount, plugin.routineCount,
                            plugin.festivalCount, plugin.growthRouteCount,
                            plugin.tonePackCount, plugin.memoryTraitCount,
                            plugin.randomEventCount, plugin.themeCount,
                        ) + if (plugin.attachmentCount > 0) {
                            " · 场景图 ${plugin.attachmentCount} 张"
                        } else {
                            ""
                        }
                    ),
                    style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                )
            }
            TextButton(onClick = onToggleExpand) {
                Text(if (expanded) t("收起") else t("管理"))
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
        Text(t("词包（指令内容）"), style = MaterialTheme.typography.titleSmall)
        plugin.instructions.forEach { instruction ->
            SwitchRow(
                title = instruction.name,
                hint = instructionHint(instruction),
                checked = instruction.id in plugin.enabledInstructions,
                enabled = !busy,
            ) { enabled -> onInstructionToggle(instruction.id, enabled) }
        }
    }
    if (plugin.themeCount > 0) {
        // 主题绑定只留外观页一套，管理页不再有按角色开关（双绑定合并）。
        ThemeBindingHint()
    }
    if (!plugin.isThemeOnly()) {
        val scoped = scopedPluginCharacters(plugin.characters)
        if (scoped.isNotEmpty()) {
            Spacer(Modifier.height(6.dp))
            Text(t("对哪些角色生效"), style = MaterialTheme.typography.titleSmall)
            if (plugin.appliesTo?.mode == "character_packages" ||
                plugin.appliesTo?.mode == "selected"
            ) {
                Text(
                    t("只列这个包范围内的 TA，范围外的不生效。"),
                    style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                )
            }
            scoped.forEach { character ->
                SwitchRow(
                    title = character.name.ifBlank { t("角色 ${character.characterId}") },
                    hint = if (character.enabled) t("对 TA 生效") else t("已对 TA 关闭"),
                    checked = character.enabled,
                    enabled = !busy,
                ) { enabled -> onCharacterToggle(character.characterId, enabled) }
            }
        }
    }
    if (plugin.personalityTemplates.isNotEmpty()) {
        Spacer(Modifier.height(6.dp))
        Text(t("性格模板"), style = MaterialTheme.typography.titleSmall)
        plugin.personalityTemplates.forEach { template ->
            Text(
                "· ${template.name}" +
                    if (template.detail.isNotBlank()) "：${template.detail}" else "",
                style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
            )
        }
        Text(
            t("性格模板已存好，捏新角色时可以在顶部选用填充。"),
            style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
        )
    }
    if (plugin.statusTemplates.isNotEmpty()) {
        Spacer(Modifier.height(6.dp))
        Text(t("状态字段模板"), style = MaterialTheme.typography.titleSmall)
        plugin.statusTemplates.forEach { template ->
            StatusTemplateRow(plugin, template.id, template.name, template.detail, busy) {
                characterId -> onApplyStatusTemplate(template.id, characterId)
            }
        }
    }
    Spacer(Modifier.height(12.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedButton(onClick = onExport, enabled = !busy) { Text(t("导出分享")) }
        OutlinedButton(onClick = onUninstall, enabled = !busy) {
            Text(t("卸载"), color = Palette.Danger)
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
        TextButton(onClick = { picking = true }, enabled = !busy) { Text(t("应用到角色")) }
    }
    if (picking) {
        ThemedDialog(
            title = "把「$name」应用到谁？",
            onDismiss = { picking = false },
            content = {
                Column {
                    val scoped = scopedPluginCharacters(plugin.characters)
                    if (scoped.isEmpty()) {
                        Text(t("这个包范围内还没有角色。"), color = Palette.Muted)
                    }
                    scoped.forEach { character ->
                        TextButton(onClick = {
                            picking = false
                            onApply(character.characterId)
                        }) {
                            Text(character.name.ifBlank { t("角色 ${character.characterId}") })
                        }
                    }
                    Text(
                        t("同名字段会跳过，不覆盖角色已有的值。应用后字段归角色自己，卸载插件不会删。"),
                        style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                    )
                }
            },
            buttons = {
                DialogButtons(
                    confirmLabel = t("知道了"),
                    onDismiss = { picking = false },
                    onConfirm = { picking = false },
                )
            },
        )
    }
}

private fun instructionHint(instruction: PluginInstruction): String {
    val kind = if (instruction.kind == "instruction") t("指令词包") else t("文风词包")
    return "$kind · ${t(instruction.level)}"
}

@Composable
private fun PluginImportConfirmDialog(
    preview: PluginPreview,
    busy: Boolean,
    ignoredCount: Int = 0,
    markdownCount: Int = 0,
    characters: List<ScopeCharacter> = emptyList(),
    onDismiss: () -> Unit,
    onConfirm: (List<String>, List<Long>) -> Unit,
) {
    val checked = remember(preview.id) { mutableStateListOf<String>() }
    // 「给谁用」预选：按包声明算（没声明预选全部并明示），可取消勾选。
    // 纯主题包不问给谁用（绑定走外观页），enabled 传空。
    val themeOnly = preview.isThemeOnlyPreview()
    val selectedCharacters = remember(preview.id, characters.size) {
        mutableStateListOf<Long>().apply {
            if (!themeOnly) {
                addAll(
                    preselectedCharacterIds(
                        preview.appliesTo,
                        preview.preselectedCharacterIds,
                        characters.map { it.id },
                    )
                )
            }
        }
    }
    ThemedDialog(
        title = if (preview.alreadyInstalled) "更新插件「${preview.name}」？" else "安装插件「${preview.name}」？",
        onDismiss = onDismiss,
        content = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                PluginImportMeta(preview, ignoredCount, markdownCount)
                PluginCategoriesLine(preview)
                InitialMemoriesSection(preview.initialMemories)
                if (themeOnly) {
                    Spacer(Modifier.height(12.dp))
                    Text(t("给谁用"), style = MaterialTheme.typography.titleSmall)
                    ThemeBindingHint()
                } else {
                    PluginScopePicker(preview, characters, selectedCharacters)
                }
                PluginInstructionList(preview.instructions, checked)
            }
        },
        buttons = {
            DialogButtons(
                confirmLabel = if (busy) t("正在安装…") else if (preview.alreadyInstalled) t("覆盖更新") else t("安装"),
                onDismiss = onDismiss,
                onConfirm = {
                    onConfirm(checked.toList(), selectedCharacters.toList())
                },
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
    SectionTitle(t("插件包词包"))
    PaperCard {
        Text(
            t("来自已装插件包的剧场级词包，与角色资料页的剧场提示词共存、互不覆盖。") +
                t("只在小剧场演出时生效，日常聊天永远不读。"),
            style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
        )
        LabeledField(
            t("词包内容"), promptPack, { promptPack = it },
            t("把剧场级词包内容粘在这里"),
            singleLine = false, minLines = 5,
        )
        Spacer(Modifier.height(10.dp))
        Button(
            onClick = {
                scope.launch {
                    runCatching {
                        Api.putSettings(JSONObject().put("prompt_pack", promptPack))
                    }.onSuccess { promptPack = it.promptPack; showMessage(t("词包保存好了。")) }
                        .onFailure { showMessage(friendlyError(it, t("保存失败。"))) }
                }
            },
            colors = ButtonDefaults.buttonColors(containerColor = Palette.Accent),
        ) { Text(t("保存词包")) }
    }
}

/** 角色扩展入住确认（0.1.10）：预览全量明示，指令类默认关、勾选才生效。 */
@Composable
private fun CharacterExtensionConfirmDialog(
    preview: CharacterExtensionPreview,
    busy: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (String, String, Boolean, Boolean, Boolean, String,
        com.tazai.app.data.ModeSwitches) -> Unit,
) {
    var relationship by remember(preview.name) {
        mutableStateOf(preview.relationshipSuggestion.ifBlank { t("陌生人") })
    }
    var mode by remember { mutableStateOf("long") }
    var modeSwitches by remember {
        mutableStateOf(com.tazai.app.data.defaultModeSwitches("long"))
    }
    // 0.1.18：包里判不出性别时为空，选了才能确认入住，不默认女。
    var gender by remember(preview.name) { mutableStateOf(preview.gender) }
    var enableRules by remember { mutableStateOf(false) }
    var enableStatus by remember { mutableStateOf(false) }
    var enableRegex by remember { mutableStateOf(false) }
    ThemedDialog(
        title = "让「${preview.name}」入住？",
        onDismiss = onDismiss,
        content = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                CharacterExtensionMeta(preview)
                Spacer(Modifier.height(12.dp))
                LabeledField(
                    t("你们的关系起点"), relationship, { relationship = it },
                    t("比如 陌生人、朋友、恋人、青梅竹马"),
                )
                Spacer(Modifier.height(6.dp))
                GenderDropdown(gender, { gender = it })
                if (gender.isBlank()) {
                    Text(
                        t("这个包没写明性别，选一个才能入住，不会默认按「女」。"),
                        style = MaterialTheme.typography.bodySmall, color = Palette.Danger,
                    )
                }
                Spacer(Modifier.height(10.dp))
                ModePicker(mode, modeSwitches, { m, sw -> mode = m; modeSwitches = sw })
                Spacer(Modifier.height(10.dp))
                Text(
                    t("下面三项默认关，勾选才生效："),
                    style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                )
                if (preview.theaterRulesChars > 0) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(enableRules, { enableRules = it })
                        Text(t("剧场规则（${preview.theaterRulesChars} 字，只在小剧场生效）"))
                    }
                }
                if (preview.statusLabels.isNotEmpty()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(enableStatus, { enableStatus = it })
                        Text(t("状态字段（演出时显示状态栏）"))
                    }
                }
                if (preview.regexCount > 0) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(enableRegex, { enableRegex = it })
                        Text(t("简单正则（${preview.regexCount} 条，改写回复文本）"))
                    }
                }
            }
        },
        buttons = {
            DialogButtons(
                confirmLabel = if (busy) t("正在入住…") else t("确认入住"),
                onDismiss = onDismiss,
                onConfirm = {
                    onConfirm(
                        relationship.trim(), gender, enableRules, enableStatus, enableRegex,
                        mode, modeSwitches,
                    )
                },
                confirmEnabled = !busy && relationship.isNotBlank() && gender.isNotBlank(),
                dismissEnabled = !busy,
            )
        },
    )
}

/** 角色扩展入住预览明示（从 CharacterExtensionConfirmDialog 拆出，纯 UI）。 */
@Composable
private fun CharacterExtensionMeta(preview: CharacterExtensionPreview) {
    val meta = listOf(
        preview.gender.takeIf { it.isNotBlank() }?.let { t(it) } ?: "",
        preview.age?.let { t("$it 岁") } ?: "",
        if (preview.hasAvatar) t("带头像") else t("无头像"),
    ).filter { it.isNotBlank() }.joinToString(" · ")
    Text(meta, style = MaterialTheme.typography.bodyMedium, color = Palette.Muted)
    Spacer(Modifier.height(3.dp))
    AuthorSignatureLine(preview.author, preview.signatureStatus)
    if (preview.summary.isNotBlank()) {
        Spacer(Modifier.height(6.dp))
        Text(preview.summary, style = MaterialTheme.typography.bodyMedium)
}
Spacer(Modifier.height(6.dp))
MemoryTierLine(preview.memoryTier)
Spacer(Modifier.height(10.dp))
Text(
    t(
        "包里有：日常人设 ${preview.personaChars} 字、TA 日常 ${preview.lifeChars} 字、" +
            "世界书 ${preview.worldBookCount} 条、开场白 ${preview.openingCount} 条、" +
            "状态字段 ${preview.statusLabels.size} 个、简单正则 ${preview.regexCount} 条、" +
            "核心原文锚点 ${preview.coreAnchorCount} 段。"
    ),
    style = MaterialTheme.typography.bodyMedium,
)
if (preview.statusLabels.isNotEmpty()) {
    Spacer(Modifier.height(6.dp))
    Text(
        t("状态字段：") + preview.statusLabels.joinToString("、"),
        style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
    )
}
preview.coveragePercent?.let { pct ->
    Spacer(Modifier.height(6.dp))
    Text(
        t(
            "原卡覆盖率 ${"%.0f".format(pct)}%" +
                (preview.unplacedSegments?.let { "，未归位 $it 段" } ?: "") + "。"
        ),
        style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
    )
}
if (preview.multiCharacter) {
    Spacer(Modifier.height(6.dp))
    Text(
        t(
            "这是多角色卡：以「${preview.name}」为 TA 入住" +
                if (preview.otherCharacters.isNotEmpty()) {
                    "，其他人物（${preview.otherCharacters.joinToString("、")}）进 TA 的日常与世界书。"
                } else "。"
        ),
        style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
    )
}
preview.duplicateName?.let { dup ->
    Spacer(Modifier.height(6.dp))
    Text(
        t("⚠ 你已经有一位 TA 来自同一个包（「$dup」）。继续会再新建一位，绝不覆盖已养成的 TA。"),
        style = MaterialTheme.typography.bodySmall, color = Palette.Danger,
    )
}
(preview.warnings + preview.dropped.map { t("丢弃：$it") } +
    preview.unsupported.map { t("不支持：$it") }).forEach { line ->
    Spacer(Modifier.height(6.dp))
    Text("⚠ " + t(line), style = MaterialTheme.typography.bodySmall, color = Palette.Danger)
}
InitialMemoriesSection(preview.initialMemories)
}

/** 插件导入预览明示（从 PluginImportConfirmDialog 拆出，纯 UI）。 */
@Composable
private fun PluginImportMeta(
    preview: PluginPreview, ignoredCount: Int, markdownCount: Int = 0,
) {
    val meta = listOf(
        t("版本 ${preview.version}"),
        if (preview.alreadyInstalled) t("已装 ${preview.installedVersion}，安装将覆盖更新") else "",
    ).filter { it.isNotBlank() }.joinToString(" · ")
    Text(meta, style = MaterialTheme.typography.bodyMedium, color = Palette.Muted)
    Spacer(Modifier.height(3.dp))
    AuthorSignatureLine(preview.author, preview.signatureStatus)
    if (preview.description.isNotBlank()) {
        Spacer(Modifier.height(6.dp))
        Text(preview.description, style = MaterialTheme.typography.bodyMedium)
}
Spacer(Modifier.height(10.dp))
Text(
    // 条目数以后端预览校验为准（Markdown 内容包也一样）。
    t("包里有：") + t(preview.countsText()),
    style = MaterialTheme.typography.bodyMedium,
)
if (markdownCount > 0 && preview.markdownCount == 0) {
    Spacer(Modifier.height(6.dp))
    Text(
        t("包里有 Markdown 内容文件 $markdownCount 个，条目数以上面后端校验的结果为准。"),
        style = MaterialTheme.typography.bodyMedium,
    )
}
if (preview.attachmentCount > 0) {
    Spacer(Modifier.height(6.dp))
    Text(
        t(
            "附件场景图 ${preview.attachmentCount} 张" +
                "（共 ${preview.attachmentTotalBytes / 1024} KB），会存到本机。"
        ),
        style = MaterialTheme.typography.bodyMedium,
    )
}
if (ignoredCount > 0) {
    Spacer(Modifier.height(6.dp))
    Text(
        t("zip 里有 $ignoredCount 个不认识的文件，已忽略不导入。"),
        style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
    )
}
preview.warnings.forEach { warning ->
    Spacer(Modifier.height(6.dp))
    Text("⚠ " + t(warning), style = MaterialTheme.typography.bodySmall, color = Palette.Danger)
}
}

/** 插件指令勾选区（从 PluginImportConfirmDialog 拆出，纯 UI）。 */
@Composable
private fun PluginInstructionList(
    instructions: List<PluginInstruction>,
    checked: androidx.compose.runtime.snapshots.SnapshotStateList<String>,
) {
    if (instructions.isNotEmpty()) {
        Spacer(Modifier.height(14.dp))
        Text(t("指令内容（词包）"), style = MaterialTheme.typography.titleSmall)
        Text(
            t("词包会直接影响角色说话方式，默认不生效。你确认内容没问题再勾选开启，装好后也能在管理里改。"),
            style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
        )
        instructions.forEach { instruction ->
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
