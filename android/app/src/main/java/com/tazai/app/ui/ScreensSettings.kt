package com.tazai.app.ui

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Slider
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.tazai.app.data.Api
import com.tazai.app.data.ApiException
import com.tazai.app.data.BackupCrypto
import com.tazai.app.data.backupMarkedIncomplete
import com.tazai.app.data.backupSkippedCount
import com.tazai.app.data.AppSettings
import com.tazai.app.data.CharacterItem
import com.tazai.app.data.CharacterPrefs
import com.tazai.app.data.DEFAULT_BASE_URL
import com.tazai.app.data.DEFAULT_MODEL_NAME
import com.tazai.app.data.ModelProfile
import com.tazai.app.data.RECOMMENDED_PROVIDER_NAME
import com.tazai.app.data.PROACTIVE_OPTIONS
import com.tazai.app.data.friendlyError
import com.tazai.app.data.modelErrorChinese
import com.tazai.app.data.proactiveLabel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class SettingsPage { Hub, ChatPrefs, Plugins, Model, Tts, Data, AppLock, Logs }

/**
 * 安静时段（0.1.18）：起止时分自选（不再只有预设整点），
 * 点时间开时分选择器，选好即保存。开关行与说明分开排，不重叠。
 */
@Composable
private fun QuietHoursSection(
    quietOn: Boolean,
    startHour: Int,
    startMinute: Int,
    endHour: Int,
    endMinute: Int,
    onToggle: (Boolean) -> Unit,
    onStartChange: (Int, Int) -> Unit,
    onEndChange: (Int, Int) -> Unit,
) {
    var pickingStart by remember { mutableStateOf(false) }
    var pickingEnd by remember { mutableStateOf(false) }
    SwitchRow(
        t("安静时段"),
        t("这段时间 TA 不主动发消息，你手动让 TA 找你不受限"),
        quietOn,
    ) { on -> onToggle(on) }
    if (quietOn) {
        Spacer(Modifier.height(8.dp))
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            QuietTimeButton(
                label = t("开始"),
                hour = startHour, minute = startMinute,
                modifier = Modifier.weight(1f),
            ) { pickingStart = true }
            Text(t("到"), color = Palette.Muted)
            QuietTimeButton(
                label = t("结束"),
                hour = endHour, minute = endMinute,
                modifier = Modifier.weight(1f),
            ) { pickingEnd = true }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            if (startHour == endHour && startMinute == endMinute) {
                t("开始和结束是同一时间，等于没有安静时段，换个时间吧。")
            } else {
                t(
                    "每天 ${quietTimeLabel(startHour, startMinute)} 到 " +
                        "${quietTimeLabel(endHour, endMinute)}，TA 安安静静不主动找你。"
                )
            },
            style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
        )
    }
    if (pickingStart) {
        QuietTimePickerDialog(
            title = t("安静时段从几点开始"),
            hour = startHour, minute = startMinute,
            onDismiss = { pickingStart = false },
            onConfirm = { h, m -> pickingStart = false; onStartChange(h, m) },
        )
    }
    if (pickingEnd) {
        QuietTimePickerDialog(
            title = t("安静时段到几点结束"),
            hour = endHour, minute = endMinute,
            onDismiss = { pickingEnd = false },
            onConfirm = { h, m -> pickingEnd = false; onEndChange(h, m) },
        )
    }
}

private fun quietTimeLabel(hour: Int, minute: Int): String =
    "%02d:%02d".format(hour.coerceIn(0, 23), minute.coerceIn(0, 59))

/** 起/止时间按钮：标签 + 大号时间，点开选择器。 */
@Composable
private fun QuietTimeButton(
    label: String,
    hour: Int,
    minute: Int,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    OutlinedButton(
        onClick = onClick,
        modifier = modifier.height(56.dp),
        shape = RoundedCornerShape(14.dp),
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                t(label),
                style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
            )
            Text(
                quietTimeLabel(hour, minute),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold, color = Palette.Ink,
            )
        }
    }
}

/** 时分选择弹窗（24 小时制表盘），确定即保存，点外/取消不改。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun QuietTimePickerDialog(
    title: String,
    hour: Int,
    minute: Int,
    onDismiss: () -> Unit,
    onConfirm: (Int, Int) -> Unit,
) {
    val state = rememberTimePickerState(
        initialHour = hour.coerceIn(0, 23),
        initialMinute = minute.coerceIn(0, 59),
        is24Hour = true,
    )
    ThemedDialog(
        title = title,
        onDismiss = onDismiss,
        content = {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                TimePicker(state = state)
            }
        },
        buttons = {
            DialogButtons(
                confirmLabel = t("就这个时间"),
                onDismiss = onDismiss,
                onConfirm = { onConfirm(state.hour, state.minute) },
            )
        },
    )
}

/** 聊天偏好（0.1.14 分区版，照设计稿）：小剧场选项 / 流式输出 /
 *  TA 主动联系（含安静时段）/ 天气感知（含名字城市）。 */
@Composable
fun ChatPrefsScreen(
    section: String = "",
    characters: List<CharacterItem>,
    onBack: () -> Unit,
    showMessage: (String) -> Unit,
) {
    val prefsMap = remember { mutableStateMapOf<Long, CharacterPrefs>() }
    val scope = rememberCoroutineScope()
    var userName by remember { mutableStateOf("") }
    var userCity by remember { mutableStateOf("") }
    // 主身份（0.1.18）：性别/代词/一句话设定，与名字城市一起保存回显。
    var userGender by remember { mutableStateOf("") }
    var userPronoun by remember { mutableStateOf("") }
    var userIntro by remember { mutableStateOf("") }
    var savingName by remember { mutableStateOf(false) }
    var weatherStatus by remember { mutableStateOf<List<com.tazai.app.data.WeatherStatus>>(emptyList()) }
    var checkingWeather by remember { mutableStateOf(false) }
    var theaterChoices by remember { mutableStateOf(true) }
    var streaming by remember { mutableStateOf(true) }
    var weatherOn by remember { mutableStateOf(true) }
    var quietOn by remember { mutableStateOf(false) }
    var quietStart by remember { mutableStateOf(23) }
    var quietEnd by remember { mutableStateOf(8) }
    val quietContext = LocalContext.current
    var quietStartMinute by remember {
        mutableStateOf(
            quietContext.getSharedPreferences("tazai_ui", android.content.Context.MODE_PRIVATE)
                .getInt("quiet_start_minute", 0).coerceIn(0, 59)
        )
    }
    var quietEndMinute by remember {
        mutableStateOf(
            quietContext.getSharedPreferences("tazai_ui", android.content.Context.MODE_PRIVATE)
                .getInt("quiet_end_minute", 0).coerceIn(0, 59)
        )
    }
    // 分区落点（0.1.17 首帧直达，不动画滚）：0 头 / 1 剧场 / 2 流式 /
    // 3 主动联系 / 之后每位角色一张频率卡（没角色时一张空状态卡）/
    // 最后天气感知（含名字城市）。weather/identity 索引旧版多算了一位。
    val targetIndex = when (section) {
        "theater" -> 1; "streaming" -> 2; "proactive" -> 3
        "weather", "identity" -> 4 + maxOf(1, characters.size)
        else -> 0
    }
    val listState = key(section) {
        androidx.compose.foundation.lazy.rememberLazyListState(
            initialFirstVisibleItemIndex = targetIndex,
        )
    }

    LaunchedEffect(characters) {
        runCatching { Api.settings() }.onSuccess {
            userName = it.userName; userCity = it.userCity; weatherStatus = it.weatherStatus
            userGender = it.userGender; userPronoun = it.userPronoun; userIntro = it.userIntro
            theaterChoices = it.theaterChoicesEnabled
            streaming = it.streamingEnabled
            weatherOn = it.weatherEnabled
            quietOn = it.quietHoursEnabled
            quietStart = it.quietHoursStart; quietEnd = it.quietHoursEnd
            it.quietHoursStartMinute?.let { m -> quietStartMinute = m }
            it.quietHoursEndMinute?.let { m -> quietEndMinute = m }
        }
        characters.forEach { c ->
            runCatching { Api.prefs(c.id) }.onSuccess { prefsMap[c.id] = it }
        }
    }

    fun saveQuiet(
        on: Boolean = quietOn,
        start: Int = quietStart,
        end: Int = quietEnd,
        startMinute: Int = quietStartMinute,
        endMinute: Int = quietEndMinute,
    ) {
        // 分钟先落本机：后端分钟字段没回之前，界面显示不丢用户选的分钟。
        quietContext.getSharedPreferences("tazai_ui", android.content.Context.MODE_PRIVATE)
            .edit()
            .putInt("quiet_start_minute", startMinute.coerceIn(0, 59))
            .putInt("quiet_end_minute", endMinute.coerceIn(0, 59))
            .apply()
        scope.launch {
            runCatching {
                Api.putSettings(
                    JSONObject().put("quiet_hours_enabled", on)
                        .put("quiet_hours_start", start).put("quiet_hours_end", end)
                        .put("quiet_hours_start_minute", startMinute.coerceIn(0, 59))
                        .put("quiet_hours_end_minute", endMinute.coerceIn(0, 59))
                )
            }.onSuccess {
                quietOn = it.quietHoursEnabled
                quietStart = it.quietHoursStart; quietEnd = it.quietHoursEnd
                it.quietHoursStartMinute?.let { m -> quietStartMinute = m }
                it.quietHoursEndMinute?.let { m -> quietEndMinute = m }
            }.onFailure { showMessage(friendlyError(it, t("保存失败。"))) }
        }
    }

    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize().padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            ScreenHeader(t("聊天偏好"), t("小剧场、回复方式、主动联系与天气"), onBack)
        }
        item {
            SettingsSectionCard(
                t("小剧场选项"), t("显示选项：每轮正文下方给出可点的说法和做法"),
                highlighted = section == "theater",
            ) {
                SwitchRow(
                    t("显示选项"),
                    t("开着时每轮演出下方给三个短选项；关掉只留输入框，自己写台词或动作"),
                    theaterChoices,
                ) { on ->
                    theaterChoices = on
                    scope.launch {
                        runCatching {
                            Api.putSettings(JSONObject().put("theater_choices_enabled", on))
                        }.onSuccess { theaterChoices = it.theaterChoicesEnabled }
                            .onFailure {
                                theaterChoices = !on
                                showMessage(friendlyError(it, t("保存失败。")))
                            }
                    }
                }
            }
        }
        item {
            SettingsSectionCard(
                t("流式输出"), t("逐字显示回复；关掉后等整段生成完再一次出现"),
                highlighted = section == "streaming",
            ) {
                SwitchRow(
                    t("逐字显示回复"),
                    t("开着时回复逐字出现，不用等整段；小剧场选项随正文一起出"),
                    streaming,
                ) { on ->
                    streaming = on
                    scope.launch {
                        runCatching {
                            Api.putSettings(JSONObject().put("streaming_enabled", on))
                        }.onSuccess { streaming = it.streamingEnabled }
                            .onFailure {
                                streaming = !on
                                showMessage(friendlyError(it, t("保存失败。")))
                            }
                    }
                }
            }
        }
        item {
            SettingsSectionCard(
                t("TA 主动联系"), t("全局安静时段在这里；每个 TA 的主动频率在下方单独调"),
                highlighted = section == "proactive",
            ) {
                QuietHoursSection(
                    quietOn = quietOn,
                    startHour = quietStart,
                    startMinute = quietStartMinute,
                    endHour = quietEnd,
                    endMinute = quietEndMinute,
                    onToggle = { on -> quietOn = on; saveQuiet(on = on) },
                    onStartChange = { h, m ->
                        quietStart = h; quietStartMinute = m
                        saveQuiet(start = h, startMinute = m)
                    },
                    onEndChange = { h, m ->
                        quietEnd = h; quietEndMinute = m
                        saveQuiet(end = h, endMinute = m)
                    },
                )
            }
        }
        if (characters.isEmpty()) {
            item { EmptyState(t("还没有角色"), t("先让一位角色住进来，再回来定频率。")) }
        }
        items(characters, key = { it.id }) { c ->
            PaperCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Avatar(c.name, c.avatarPath, size = 44)
                    Spacer(Modifier.width(12.dp))
                    Column {
                        Text(c.name, style = MaterialTheme.typography.titleMedium)
                        Text(
                            t("主动频率：${proactiveLabel(prefsMap[c.id]?.proactiveFreq ?: "normal")}"),
                            style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                        )
                    }
                }
                Spacer(Modifier.height(12.dp))
                ChoiceChips(
                    PROACTIVE_OPTIONS.map { it.second },
                    proactiveLabel(prefsMap[c.id]?.proactiveFreq ?: "normal"),
                ) { label ->
                    val value = PROACTIVE_OPTIONS.first { it.second == label }.first
                    scope.launch {
                        runCatching {
                            Api.putPrefs(c.id, JSONObject().put("proactive_freq", value))
                        }.onSuccess { prefsMap[c.id] = it }
                            .onFailure { showMessage(friendlyError(it, t("保存失败。"))) }
                    }
                }
            }
        }
        item {
            SettingsSectionCard(
                t("天气感知"), t("让 TA 知道天气，自然带进聊天，不会播报天气"),
                highlighted = section == "weather" || section == "identity",
            ) {
                SwitchRow(
                    t("让 TA 知道天气"),
                    t("关掉后 TA 不再感知天气，也不会查天气"),
                    weatherOn,
                ) { on ->
                    weatherOn = on
                    scope.launch {
                        runCatching {
                            Api.putSettings(JSONObject().put("weather_enabled", on))
                        }.onSuccess { weatherOn = it.weatherEnabled }
                            .onFailure {
                                weatherOn = !on
                                showMessage(friendlyError(it, t("保存失败。")))
                            }
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text(t("你的名字"), style = MaterialTheme.typography.titleSmall)
                Text(
                    t("酒馆卡里的 {{user}} 会换成这个名字，TA 也会这样称呼你。不填的话就用「你」。"),
                    style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                )
                LabeledField(t("名字"), userName, { userName = it }, t("比如：阿哲"))
                LabeledField(t("你所在的城市（可选）"), userCity, { userCity = it },
                    t("比如：泉州。填了 TA 会知道你那边的天气"))
                Text(
                    t("你的性别、代词和一句话设定，TA 会照这个认识你；都可以不填。"),
                    style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                )
                IdentityFields(
                    gender = userGender, onGenderChange = { userGender = it },
                    pronoun = userPronoun, onPronounChange = { userPronoun = it },
                    intro = userIntro, onIntroChange = { userIntro = it },
                )
                Spacer(Modifier.height(8.dp))
                Button(
                    onClick = {
                        savingName = true
                        scope.launch {
                            runCatching {
                                Api.putSettings(
                                    JSONObject().put("user_name", userName.trim())
                                        .put("user_city", userCity.trim())
                                        .put("user_gender", userGender)
                                        .put("user_pronoun", userPronoun.trim())
                                        .put("user_intro", userIntro.trim())
                                )
                            }.onSuccess {
                                userName = it.userName
                                userCity = it.userCity
                                userGender = it.userGender
                                userPronoun = it.userPronoun
                                userIntro = it.userIntro
                                showMessage("记住了，TA会叫你「${it.userName.ifBlank { t("你") }}」。")
                            }.onFailure { showMessage(friendlyError(it, t("保存失败。"))) }
                            savingName = false
                        }
                    },
                    enabled = !savingName,
                    colors = ButtonDefaults.buttonColors(containerColor = Palette.Accent),
                ) { Text(t("保存")) }
                Spacer(Modifier.height(14.dp))
                Text(t("天气查询"), style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.height(6.dp))
                if (weatherStatus.isEmpty()) {
                    Text(
                        t("还没查过天气。填好你和 TA 的城市，点下面查一下，查到什么这里会显示。"),
                        style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
                    )
                } else {
                    weatherStatus.forEach { w ->
                        Text(
                            if (w.ok) t("· ${w.city}：${w.text}（${weatherTimeLabel(w.at)}查的）") +
                                when (w.source) {
                                    "met-norway" -> t("（备源 MET Norway）")
                                    "open-meteo" -> t("（来源 Open-Meteo）")
                                    else -> ""
                                }
                            else t("· ${w.city}：没查到——${w.error}（${weatherTimeLabel(w.at)}）"),
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (w.ok) Palette.Ink else Palette.Danger,
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                OutlinedButton(
                    onClick = {
                        checkingWeather = true
                        scope.launch {
                            runCatching {
                                Api.putSettings(
                                    JSONObject().put("user_name", userName.trim())
                                        .put("user_city", userCity.trim())
                                        .put("user_gender", userGender)
                                        .put("user_pronoun", userPronoun.trim())
                                        .put("user_intro", userIntro.trim())
                                )
                                Api.weatherRefresh()
                            }.onSuccess { weatherStatus = it }
                                .onFailure { showMessage(friendlyError(it, t("查天气失败。"))) }
                            checkingWeather = false
                        }
                    },
                    enabled = !checkingWeather && weatherOn,
                ) { Text(if (checkingWeather) t("正在查…") else t("查一下天气")) }
            }
            Spacer(Modifier.height(32.dp))
        }
    }
}

/** 模型相关失败统一翻成中文：后端中文原样用，英文按原因归类。 */
private fun modelChineseError(e: Throwable, fallback: String): String {
    val code = (e as? ApiException)?.code
    val message = e.message?.takeIf { it.isNotBlank() }
    if (message == null && code.isNullOrBlank()) return fallback
    return modelErrorChinese(message, code)
}

@Composable
private fun ModelRolePill(text: String, primary: Boolean) {
    Box(
        Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(if (primary) Palette.Accent else Palette.AccentSoft)
            .padding(horizontal = 8.dp, vertical = 2.dp)
    ) {
        Text(
            text,
            style = MaterialTheme.typography.bodySmall,
            color = if (primary) Palette.Card else Palette.Accent,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

/**
 * 模型设置：多套配置列表。日常用主用，主用连不上自动切备用；
 * 记忆/日记/摘要等后台活可用便宜快的后台模型，没设或失败回退聊天模型。
 * 可新增/编辑/删除、设主用/备用/后台、测试连接。密钥只显示已填与掩码。
 */
@Composable
fun ModelSettingsScreen(
    section: String = "",
    onBack: () -> Unit,
    showMessage: (String) -> Unit,
) {
    var profiles by remember { mutableStateOf<List<ModelProfile>?>(null) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var busyAction by remember { mutableStateOf<String?>(null) }
    var editing by remember { mutableStateOf<ModelProfile?>(null) }
    var creating by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf<ModelProfile?>(null) }
    var showKeyGuide by remember { mutableStateOf(false) }
    val testResults = remember { mutableStateMapOf<Long, String>() }
    val testOk = remember { mutableStateMapOf<Long, Boolean>() }
    val scope = rememberCoroutineScope()

    suspend fun refreshProfiles(): Boolean =
        runCatching { Api.modelProfiles() }
            .onSuccess { profiles = it; loadError = null }
            .onFailure {
                loadError = modelChineseError(it, t("模型配置加载失败，再试一次。"))
            }
            .isSuccess

    LaunchedEffect(Unit) { refreshProfiles() }

    if (showKeyGuide) {
        ModelKeyGuideScreen(onBack = { showKeyGuide = false })
        return
    }
    if (creating || editing != null) {
        ModelProfileForm(
            initial = editing,
            // 新增时若当前没有带密钥的主用，新这套自动设主用（0.1.17）：
            // 跳过引导后补配、或主用是没密钥的空配置时，填好就能聊，
            // 不用再手动点一次「设为主用」。已有带密钥主用则不抢。
            makePrimaryOnCreate = profiles != null &&
                profiles?.none { it.isPrimary && it.apiKeySet } == true,
            onCancel = { creating = false; editing = null },
            onSaved = { wasNew ->
                creating = false
                editing = null
                scope.launch {
                    if (refreshProfiles()) {
                        showMessage(if (wasNew) t("新增好了。") else t("保存好了。"))
                    } else {
                        showMessage(t("已经保存，但列表没刷新出来，点重试看看。"))
                    }
                }
            },
            showMessage = showMessage,
        )
        return
    }

    fun setRole(profile: ModelProfile, primary: Boolean) {
        if (busyAction != null) return
        busyAction = (if (primary) "primary-" else "fallback-") + profile.id
        scope.launch {
            val result = runCatching {
                // 带全字段提交（密钥不传表示不改），部分更新和全量替换的后端都吃；
                // 一套配置只占一个角色，设主用时同时清掉自己的备用标记，反之亦然。
                Api.updateModelProfile(
                    profile.id,
                    JSONObject()
                        .put("name", profile.name)
                        .put("base_url", profile.baseUrl)
                        .put("model", profile.model)
                        .put("is_primary", primary)
                        .put("is_fallback", !primary),
                )
            }
            if (result.isSuccess) {
                if (refreshProfiles()) {
                    showMessage(
                        "已把「${profile.name.ifBlank { t("未命名配置") }}」设为" +
                            if (primary) t("主用。") else t("备用，主用连不上时会自动切过来。")
                    )
                } else {
                    showMessage(t("已经设好了，但列表没刷新出来，点重试看看。"))
                }
            } else {
                showMessage(
                    modelChineseError(
                        result.exceptionOrNull() ?: Exception(),
                        t("设置失败，再试一次。"),
                    )
                )
            }
            busyAction = null
        }
    }

    fun setBackground(profile: ModelProfile) {
        if (busyAction != null) return
        busyAction = "background-${profile.id}"
        scope.launch {
            val result = runCatching {
                Api.updateModelProfile(
                    profile.id,
                    JSONObject()
                        .put("name", profile.name)
                        .put("base_url", profile.baseUrl)
                        .put("model", profile.model)
                        .put("is_primary", profile.isPrimary)
                        .put("is_fallback", profile.isFallback)
                        .put("is_background", !profile.isBackground),
                )
            }
            if (result.isSuccess) {
                if (refreshProfiles()) {
                    showMessage(
                        if (profile.isBackground) {
                            t("已取消后台模型，后台活改用聊天模型。")
                        } else {
                            "已把「${profile.name.ifBlank { t("未命名配置") }}」设为后台模型，" +
                                t("记忆、日记和摘要这些活会用它，失败自动回退聊天模型。")
                        }
                    )
                } else {
                    showMessage(t("已经设好了，但列表没刷新出来，点重试看看。"))
                }
            } else {
                showMessage(modelChineseError(
                    result.exceptionOrNull() ?: Exception(), t("设置失败，再试一次。"),
                ))
            }
            busyAction = null
        }
    }

    fun testConnection(profile: ModelProfile) {
        if (busyAction != null) return
        busyAction = "test-${profile.id}"
        testResults.remove(profile.id)
        testOk.remove(profile.id)
        scope.launch {
            runCatching { Api.testModelProfile(profile.id) }
                .onSuccess {
                    testResults[profile.id] = it.message
                    testOk[profile.id] = it.ok
                }
                .onFailure {
                    val reason = modelChineseError(it, t("再试一次。"))
                    testResults[profile.id] =
                        if (reason.startsWith("连接失败")) reason else "连接失败：$reason"
                    testOk[profile.id] = false
                }
            busyAction = null
        }
    }

    fun deleteProfile(profile: ModelProfile) {
        if (busyAction != null) return
        busyAction = "delete-${profile.id}"
        scope.launch {
            val result = runCatching { Api.deleteModelProfile(profile.id) }
            if (result.isSuccess) {
                testResults.remove(profile.id)
                testOk.remove(profile.id)
                if (refreshProfiles()) {
                    showMessage("已删除「${profile.name.ifBlank { t("未命名配置") }}」。")
                } else {
                    showMessage(t("已经删除，但列表没刷新出来，点重试看看。"))
                }
            } else {
                showMessage(
                    modelChineseError(
                        result.exceptionOrNull() ?: Exception(),
                        t("删除失败，再试一次。"),
                    )
                )
            }
            busyAction = null
        }
    }

    val primaryProfile = profiles?.firstOrNull { it.isPrimary } ?: profiles?.firstOrNull()
    val backgroundProfile = profiles?.firstOrNull { it.isBackground }
    // 重设计稿（0.4.0）：状态条 → 现在谁在干活 → 配置列表 → 折叠说明。
    // 聊天/后台/深度思考同在「谁在干活」一张卡，深链都落到它。
    val modelTargetIndex = when (section) {
        "chat", "background", "thinking" -> 1
        else -> 0
    }
    val modelListState = key(section) {
        androidx.compose.foundation.lazy.rememberLazyListState(
            initialFirstVisibleItemIndex = modelTargetIndex,
        )
    }
    LazyColumn(
        state = modelListState,
        modifier = Modifier.fillMaxSize().padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            ScreenHeader(
                t("模型"),
                t("聊天 · 后台 · 深度思考，密钥填在每套配置里，只保存在这台手机上。"),
                onBack,
            )
            ModelStatusBar(
                profiles = profiles,
                primary = primaryProfile,
                busy = busyAction != null,
                onFillKey = {
                    val target = primaryProfile
                    if (target != null) editing = target else creating = true
                },
                onGuide = { showKeyGuide = true },
            )
        }
        item {
            ModelWhoWorking(
                primary = primaryProfile,
                background = backgroundProfile,
                busy = busyAction != null,
                highlighted = section in listOf("chat", "background", "thinking"),
                onCreate = { creating = true },
                onEditPrimary = { primaryProfile?.let { editing = it } },
                onToggleFollow = { follow ->
                    if (follow && backgroundProfile != null) {
                        setBackground(backgroundProfile)
                    } else if (!follow) {
                        showMessage(t("在下方配置列表里，点一套的「后台」。"))
                    }
                },
                onTemperature = { value ->
                    primaryProfile?.let { p ->
                        scope.launch {
                            runCatching {
                                Api.updateModelProfile(
                                    p.id,
                                    JSONObject().put(
                                        "temperature",
                                        value?.let { it as Any } ?: JSONObject.NULL,
                                    ),
                                )
                            }.onSuccess { refreshProfiles() }
                                .onFailure {
                                    showMessage(modelChineseError(it, t("温度没保存上。")))
                                }
                        }
                    }
                },
                onThinking = { mode ->
                    primaryProfile?.let { p ->
                        scope.launch {
                            runCatching {
                                Api.updateModelProfile(
                                    p.id,
                                    JSONObject().put("thinking_mode", mode),
                                )
                            }.onSuccess { refreshProfiles() }
                                .onFailure {
                                    showMessage(modelChineseError(it, t("没保存上。")))
                                }
                        }
                    }
                },
            )
        }
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    t("我的配置"),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    t("${profiles?.size ?: 0} 套"),
                    style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                )
                Spacer(Modifier.width(10.dp))
                OutlinedButton(
                    onClick = { creating = true },
                    enabled = busyAction == null,
                ) { Text(t("＋ 新增配置")) }
            }
        }
        if (loadError != null) {
            item {
                PaperCard {
                    Text(
                        t(loadError ?: ""),
                        style = MaterialTheme.typography.bodyMedium,
                        color = Palette.Danger,
                    )
                    Spacer(Modifier.height(10.dp))
                    OutlinedButton(
                        onClick = { scope.launch { refreshProfiles() } },
                        enabled = busyAction == null,
                    ) { Text(t("重试")) }
                }
            }
        }
        if (profiles == null && loadError == null) {
            item { LoadingRow(t("正在打开模型配置…")) }
        }
        if (profiles?.isEmpty() == true) {
            item {
                EmptyState(
                    t("还没有模型配置"),
                    t("点上面的「＋ 新增配置」，填接口地址、模型名和密钥就能开始聊。") +
                        t("默认模型是 $DEFAULT_MODEL_NAME。"),
                )
            }
        }
        items(profiles.orEmpty(), key = { it.id }) { profile ->
            ModelConfigCard(
                profile = profile,
                busyAction = busyAction,
                testResult = testResults[profile.id],
                testOk = testOk[profile.id],
                onTest = { testConnection(profile) },
                onEdit = { editing = profile },
                onDelete = { confirmDelete = profile },
                onPrimary = { setRole(profile, primary = true) },
                onFallback = { setRole(profile, primary = false) },
                onBackground = { setBackground(profile) },
            )
        }
        item {
            ModelFold(
                title = t("先说清三件事"),
                subtitle = t("费用 · 记忆在哪 · 内容发给谁"),
            ) {
                ModelThreeThingsContent()
            }
        }
        item {
            ModelFold(
                title = t("主备和后台怎么切换"),
                subtitle = t("连不上时怎么办"),
            ) {
                Text(
                    t("聊天：先用主用那套，连不上会自动切到备用，不用你动手。"),
                    style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    t("后台：可以另设一套便宜的；没设、或设了但失败，也会回退用聊天模型。"),
                    style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    t("旧配置：已停用的模型会自动切换为 $DEFAULT_MODEL_NAME，不用手动改。"),
                    style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    t("密钥：在每套配置的「编辑」里填，只保存在这台手机上，不随备份导出；每套卡片上都标着已填（掩码）还是没填。"),
                    style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    t("还没填密钥也能先逛：导入角色、看手账都没问题，数据都留着；回来把密钥粘进配置，点测试连接就能聊，不用重来。"),
                    style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
                )
            }
        }
        item { Spacer(Modifier.height(32.dp)) }
    }


    confirmDelete?.let { profile ->
        ConfirmDialog(
            title = t("删除这套配置？"),
            text = buildString {
                append("「${profile.name.ifBlank { t("未命名配置") }}」会被删掉，保存的密钥也一起删。")
                if (profile.isPrimary) {
                    append(t("它现在是主用，删掉后如果没有主用了，记得把另一套设为主用。"))
                } else if (profile.isFallback) {
                    append(t("它现在是备用，删掉后主用连不上时就没有自动切换了。"))
                }
                if (profile.isBackground) {
                    append(t("它还是后台模型，删掉后后台活改用聊天模型。"))
                }
            },
            confirmLabel = t("删除"),
            danger = true,
            onDismiss = { confirmDelete = null },
            onConfirm = {
                confirmDelete = null
                deleteProfile(profile)
            },
        )
    }
}

/**
 * 顶部密钥状态条（重设计稿）：红=还不能聊天，直达填密钥+教程；
 * 绿=可以聊天。加载中先不报状态，免得闪一下红。
 */
@Composable
private fun ModelStatusBar(
    profiles: List<ModelProfile>?,
    primary: ModelProfile?,
    busy: Boolean,
    onFillKey: () -> Unit,
    onGuide: () -> Unit,
) {
    if (profiles == null) return
    val ready = profiles.any { (it.isPrimary || it.isFallback) && it.apiKeySet }
    val missing = profiles.count { !it.apiKeySet }
    val bg = if (ready) Palette.AccentSoft else Palette.Danger.copy(alpha = 0.10f)
    val fg = if (ready) Palette.Accent else Palette.Danger
    Box(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
            .background(bg).padding(horizontal = 16.dp, vertical = 14.dp),
    ) {
        Column {
            Text(
                if (ready) t("密钥已填，可以聊天") else t("还差密钥，现在还不能聊天"),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold, color = fg,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                if (ready) {
                    t("主用连不上会自动切到备用。")
                } else if (profiles.isEmpty()) {
                    t("还没有配置。新增一套推荐路线，粘贴密钥就能聊；先逛逛、导入角色、看手账都不受影响。")
                } else {
                    t("${missing} 套还没填密钥。点下面把密钥粘进去，再点「测试连接」就能聊；先逛逛、导入角色、看手账都不受影响。")
                },
                style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
            )
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!ready) {
                    Button(
                        onClick = onFillKey,
                        enabled = !busy,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Palette.Accent,
                        ),
                    ) {
                        Text(
                            if (primary != null && !primary.apiKeySet) {
                                t("去填主用密钥")
                            } else {
                                t("去填密钥")
                            },
                        )
                    }
                }
                OutlinedButton(onClick = onGuide) {
                    Text(t("没有密钥？看申请教程（DeepSeek 为例）"))
                }
            }
        }
    }
}

/** 「现在谁在干活」一行：左干什么，右当前用哪套/哪个模型/密钥填没填。 */
@Composable
private fun ModelWorkRowHead(
    title: String,
    subtitle: String,
    profile: ModelProfile?,
    emptyText: String,
) {
    Row(verticalAlignment = Alignment.Top) {
        Column(Modifier.weight(1f)) {
            Text(
                t(title), style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                t(subtitle), style = MaterialTheme.typography.bodySmall,
                color = Palette.Muted,
            )
        }
        Column(horizontalAlignment = Alignment.End) {
            if (profile == null) {
                Text(
                    t(emptyText), style = MaterialTheme.typography.bodyMedium,
                    color = Palette.Muted,
                )
            } else {
                Text(
                    profile.name.ifBlank { t("未命名配置") },
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    profile.model.ifBlank { t("还没填模型名") },
                    style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                )
                Text(
                    if (profile.apiKeySet) t("密钥已填") else t("密钥未填"),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (profile.apiKeySet) Palette.Accent else Palette.Danger,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

/**
 * 现在谁在干活（重设计稿）：聊天/后台/深度思考三行同构，
 * 温度滑杆收进聊天行、跟随开关收进后台行、三档收进深度思考行。
 */
@Composable
private fun ModelWhoWorking(
    primary: ModelProfile?,
    background: ModelProfile?,
    busy: Boolean,
    highlighted: Boolean,
    onCreate: () -> Unit,
    onEditPrimary: () -> Unit,
    onToggleFollow: (Boolean) -> Unit,
    onTemperature: (Double?) -> Unit,
    onThinking: (String) -> Unit,
) {
    SettingsSectionCard(
        t("现在谁在干活"), t("一眼看清分工"),
        highlighted = highlighted,
    ) {
        // 聊天行 + 温度
        ModelWorkRowHead(
            "聊天", "日常聊天和小剧场正文", primary, "还没设置",
        )
        if (primary == null) {
            Spacer(Modifier.height(6.dp))
            Text(
                t("还没设置聊天模型，点「＋ 新增配置」填一套。"),
                style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
            )
            Spacer(Modifier.height(8.dp))
            OutlinedButton(onClick = onCreate, enabled = !busy) {
                Text(t("＋ 新增配置"))
            }
        } else {
            var tempOn by remember(primary.id, primary.temperature) {
                mutableStateOf(primary.temperature != null)
            }
            var temp by remember(primary.id, primary.temperature) {
                mutableStateOf((primary.temperature ?: 0.8).toFloat())
            }
            SwitchRow(
                t("回复温度"),
                if (tempOn) "越高越发散，越低越稳：${"%.1f".format(temp)}"
                else t("用服务商默认；打开可自己调，越高越发散、越低越稳"),
                tempOn,
            ) { on ->
                tempOn = on
                onTemperature(if (on) temp.toDouble() else null)
            }
            if (tempOn) {
                Slider(
                    value = temp,
                    onValueChange = { temp = it },
                    onValueChangeFinished = { onTemperature(temp.toDouble()) },
                    valueRange = 0f..2f,
                    steps = 19,
                )
                Row(Modifier.fillMaxWidth()) {
                    Text(
                        t("稳 0.0"), style = MaterialTheme.typography.bodySmall,
                        color = Palette.Muted, modifier = Modifier.weight(1f),
                    )
                    Text(
                        t("发散 2.0"), style = MaterialTheme.typography.bodySmall,
                        color = Palette.Muted,
                    )
                }
            }
            Spacer(Modifier.height(4.dp))
            OutlinedButton(onClick = onEditPrimary, enabled = !busy) {
                Text(t("编辑聊天模型"))
            }
        }
        Spacer(Modifier.height(14.dp))
        // 后台行 + 跟随开关
        ModelWorkRowHead(
            "后台", "记忆 · 日记 · 摘要 · 选项",
            background ?: primary,
            "跟随聊天模型",
        )
        SwitchRow(
            t("跟随聊天模型"),
            if (background == null) t("打开中：后台任务也用聊天模型")
            else t("现在单独用上面这套，可以比聊天模型便宜。打开开关就改用聊天那套。"),
            background == null,
        ) { follow -> onToggleFollow(follow) }
        Spacer(Modifier.height(14.dp))
        // 深度思考行 + 三档
        Row(verticalAlignment = Alignment.Top) {
            Column(Modifier.weight(1f)) {
                Text(
                    t("深度思考"), style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    t("仅支持思考的模型生效"),
                    style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                )
            }
            Column(horizontalAlignment = Alignment.End) {
                Text(
                    when (primary?.thinkingMode) {
                        "low" -> t("低"); "high" -> t("高"); else -> t("关")
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    if (primary?.thinkingMode == "off" || primary == null) {
                        t("入戏更快")
                    } else {
                        t("回复更慢")
                    },
                    style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                )
            }
        }
        if (primary == null) {
            Spacer(Modifier.height(6.dp))
            Text(
                t("先设置聊天模型，再调深度思考。"),
                style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
            )
        } else {
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("off" to "关", "low" to "低", "high" to "高")
                    .forEach { (mode, label) ->
                        if (primary.thinkingMode == mode) {
                            Button(
                                onClick = {},
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = Palette.Accent,
                                ),
                            ) { Text(t(label)) }
                        } else {
                            OutlinedButton(onClick = { onThinking(mode) }) {
                                Text(t(label))
                            }
                        }
                    }
            }
            Spacer(Modifier.height(6.dp))
            Text(
                t("默认关，入戏更快。仅 DeepSeek 接口生效。"),
                style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
            )
        }
    }
}

/**
 * 配置卡（重设计稿）：密钥状态整行醒目+去填/更换；
 * 第一排测试连接/编辑，第二排主用/备用/后台，删除收右上小字。
 */
@Composable
private fun ModelConfigCard(
    profile: ModelProfile,
    busyAction: String?,
    testResult: String?,
    testOk: Boolean?,
    onTest: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onPrimary: () -> Unit,
    onFallback: () -> Unit,
    onBackground: () -> Unit,
) {
    PaperCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                profile.name.ifBlank { t("未命名配置") },
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f),
            )
            if (profile.isPrimary) {
                ModelRolePill(t("主用"), primary = true)
                Spacer(Modifier.width(6.dp))
            }
            if (profile.isFallback) {
                ModelRolePill(t("备用"), primary = false)
                Spacer(Modifier.width(6.dp))
            }
            if (profile.isBackground) {
                ModelRolePill(t("后台"), primary = false)
                Spacer(Modifier.width(6.dp))
            }
            Text(
                t("删除"),
                style = MaterialTheme.typography.bodySmall, color = Palette.Danger,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(Palette.Danger.copy(alpha = 0.08f))
                    .clickable(enabled = busyAction == null) { onDelete() }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
            )
        }
        Spacer(Modifier.height(6.dp))
        Text(
            t("模型：${profile.model.ifBlank { t("还没填模型名") }}"),
            style = MaterialTheme.typography.bodyMedium,
        )
        if (profile.baseUrl.isNotBlank()) {
            Text(
                profile.baseUrl,
                style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
            )
        }
        Spacer(Modifier.height(10.dp))
        // 密钥状态整行：红=还没填，绿=已填掩码，右侧直达编辑。
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                .background(
                    if (profile.apiKeySet) Palette.AccentSoft
                    else Palette.Danger.copy(alpha = 0.10f),
                )
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                if (profile.apiKeySet) {
                    t("密钥已填") +
                        if (profile.apiKeyMasked.isNotBlank()) {
                            " ${profile.apiKeyMasked}"
                        } else {
                            ""
                        }
                } else {
                    t("还没填密钥")
                },
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = if (profile.apiKeySet) Palette.Accent else Palette.Danger,
                modifier = Modifier.weight(1f),
            )
            OutlinedButton(onClick = onEdit, enabled = busyAction == null) {
                Text(if (profile.apiKeySet) t("更换") else t("去填"))
            }
        }
        testResult?.let { result ->
            Spacer(Modifier.height(8.dp))
            Text(
                t(result),
                style = MaterialTheme.typography.bodyMedium,
                color = if (testOk == true) Palette.Accent else Palette.Danger,
            )
        }
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = onTest,
                enabled = busyAction == null,
                modifier = Modifier.weight(1f),
            ) {
                Text(
                    if (busyAction == "test-${profile.id}") t("测试中…")
                    else t("测试连接"),
                )
            }
            OutlinedButton(
                onClick = onEdit,
                enabled = busyAction == null,
                modifier = Modifier.weight(1f),
            ) { Text(t("编辑")) }
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (profile.isPrimary) {
                Button(
                    onClick = {},
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Palette.Accent,
                    ),
                ) { Text(t("已是主用")) }
            } else {
                OutlinedButton(
                    onClick = onPrimary,
                    enabled = busyAction == null,
                    modifier = Modifier.weight(1f),
                ) { Text(t("设为主用")) }
            }
            if (profile.isFallback) {
                Button(
                    onClick = {},
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Palette.Accent,
                    ),
                ) { Text(t("已是备用")) }
            } else {
                OutlinedButton(
                    onClick = onFallback,
                    enabled = busyAction == null,
                    modifier = Modifier.weight(1f),
                ) { Text(t("设为备用")) }
            }
            if (profile.isBackground) {
                Button(
                    onClick = onBackground,
                    enabled = busyAction == null,
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Palette.Accent,
                    ),
                ) { Text(t("已是后台")) }
            } else {
                OutlinedButton(
                    onClick = onBackground,
                    enabled = busyAction == null,
                    modifier = Modifier.weight(1f),
                ) { Text(t("设为后台")) }
            }
        }
        if (profile.isBackground) {
            Spacer(Modifier.height(6.dp))
            Text(
                t("点「已是后台」取消，改用聊天模型。"),
                style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
            )
        }
    }
}

/** 折叠说明（重设计稿）：默认收起不占屏，标题带内容提示。 */
@Composable
private fun ModelFold(
    title: String,
    subtitle: String,
    content: @Composable () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    PaperCard(onClick = { expanded = !expanded }) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    title, style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    subtitle, style = MaterialTheme.typography.bodySmall,
                    color = Palette.Muted,
                )
            }
            Text(
                if (expanded) "⌄" else "›",
                color = Palette.Muted, style = MaterialTheme.typography.titleLarge,
            )
        }
        if (expanded) {
            Spacer(Modifier.height(10.dp))
            content()
        }
    }
}


/**
 * 新增/编辑一套模型配置。失败时停留在表单并中文提示，已填内容原样保留；
 * 编辑时密钥留空表示不改。已保存的配置可拉取接口模型列表点选填入。
 */
@Composable
private fun ModelProfileForm(
    initial: ModelProfile?,
    makePrimaryOnCreate: Boolean = false,
    onCancel: () -> Unit,
    onSaved: (Boolean) -> Unit,
    showMessage: (String) -> Unit,
) {
    // 新增默认推荐路线（0.2.2）：名称/地址/模型自动填、深度思考默认关，
    // 用户只粘贴密钥就能保存；用别家改掉这几项即可。
    var name by remember { mutableStateOf(initial?.name ?: RECOMMENDED_PROVIDER_NAME) }
    var baseUrl by remember {
        mutableStateOf(initial?.baseUrl?.ifBlank { DEFAULT_BASE_URL } ?: DEFAULT_BASE_URL)
    }
    var model by remember {
        mutableStateOf(initial?.model?.ifBlank { DEFAULT_MODEL_NAME } ?: DEFAULT_MODEL_NAME)
    }
    var apiKey by remember { mutableStateOf("") }
    var thinkingMode by remember { mutableStateOf(initial?.thinkingMode ?: "off") }
    var tempOn by remember { mutableStateOf(initial?.temperature != null) }
    var temp by remember { mutableStateOf((initial?.temperature ?: 0.8).toFloat()) }
    var saving by remember { mutableStateOf(false) }
    var fetching by remember { mutableStateOf(false) }
    var formError by remember { mutableStateOf<String?>(null) }
    var fetchError by remember { mutableStateOf<String?>(null) }
    var fetchedModels by remember { mutableStateOf<List<String>>(emptyList()) }
    var fetchedOnce by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    // 拉取列表用的是已保存的地址和密钥；这两样改过就先保存再拉，
    // 免得拉到旧接口的列表还以为是新接口的。
    val savedConfigChanged = initial != null &&
        (baseUrl.trim() != initial.baseUrl || apiKey.isNotBlank())

    fun save() {
        if (saving) return
        formError = when {
            name.isBlank() -> t("给这套配置起个名字吧，比如 DeepSeek。")
            baseUrl.isBlank() -> t("接口地址还没填。")
            !baseUrl.trim().startsWith("http://") &&
                !baseUrl.trim().startsWith("https://") ->
                t("接口地址要以 http:// 或 https:// 开头。")
            model.isBlank() -> t("模型名还没填，比如 $DEFAULT_MODEL_NAME。")
            else -> null
        }
        if (formError != null) return
        saving = true
        val fields = JSONObject()
            .put("name", name.trim())
            .put("base_url", baseUrl.trim())
            .put("model", model.trim())
            .put("thinking_mode", thinkingMode)
            .put("temperature", if (tempOn) temp.toDouble() else JSONObject.NULL)
        // 编辑时带上当前主用/备用标记，免得全量替换把角色清掉；
        // 新增时若当前主用没密钥（或压根没有主用），显式传 is_primary
        // 把新这套扶正（后端也兜底）；已有带密钥主用则不传、不抢。
        if (initial != null) {
            fields.put("is_primary", initial.isPrimary)
            fields.put("is_fallback", initial.isFallback)
            fields.put("is_background", initial.isBackground)
        } else if (makePrimaryOnCreate) {
            fields.put("is_primary", true)
            fields.put("is_fallback", false)
        }
        // 密钥留空不传：编辑时表示不改已保存的，新增时表示先不填。
        if (apiKey.isNotBlank()) fields.put("api_key", apiKey.trim())
        scope.launch {
            runCatching {
                if (initial == null) Api.createModelProfile(fields)
                else Api.updateModelProfile(initial.id, fields)
            }.onSuccess {
                onSaved(initial == null)
            }.onFailure {
                // 失败保留表单：已填内容（含刚输入的密钥）都不动，改好再保存。
                formError = t("保存失败：") + modelChineseError(it, t("再试一次。")) +
                    t(" 你填的内容都还在，改好再保存。")
            }
            saving = false
        }
    }

    fun fetchModels() {
        val id = initial?.id ?: return
        if (fetching || saving || savedConfigChanged) return
        fetching = true
        fetchError = null
        scope.launch {
            runCatching { Api.modelProfileModels(id) }
                .onSuccess {
                    fetchedModels = it
                    fetchedOnce = true
                    if (it.isEmpty()) {
                        fetchError = t("这个接口没返回可用模型，可以手动填模型名。")
                    }
                }
                .onFailure {
                    fetchError = t("拉取失败：") + modelChineseError(it, t("再试一次。")) +
                        t(" 表单内容都还在，也可以手动填模型名。")
                }
            fetching = false
        }
    }

    LazyColumn(
        Modifier.fillMaxSize().padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            ScreenHeader(
                if (initial == null) t("新增模型配置") else t("编辑模型配置"),
                if (initial == null) t("填好就能聊，之后随时能改") else t("密钥留空就不改已保存的"),
                onCancel,
            )
            PaperCard {
                LabeledField(t("配置名称"), name, { name = it }, t("比如 DeepSeek"))
                LabeledField(
                    t("接口地址"), baseUrl, { baseUrl = it },
                    "比如 $DEFAULT_BASE_URL",
                    keyboardType = KeyboardType.Uri,
                )
                LabeledField(t("模型名"), model, { model = it }, "比如 $DEFAULT_MODEL_NAME")
                Text(
                    t("默认模型是 $DEFAULT_MODEL_NAME；以前填的已停用模型会自动切换为它，") +
                        t("不用手动改。"),
                    style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                )
                LabeledField(
                    t("密钥"), apiKey, { apiKey = it },
                    when {
                        initial == null -> t("填入你的 API 密钥（本地模型可留空）")
                        initial.apiKeySet && initial.apiKeyMasked.isNotBlank() ->
                            "已保存 ${initial.apiKeyMasked}，不填则不改"
                        initial.apiKeySet -> t("已保存，不填则不改")
                        else -> t("还没填密钥，填入你的 API 密钥")
                    },
                    password = true,
                    keyboardType = KeyboardType.Password,
                )
                Spacer(Modifier.height(10.dp))
                Text(t("深度思考"), style = MaterialTheme.typography.titleSmall)
                Text(
                    t("默认关，入戏更快。DeepSeek 默认开着且强度高，聊天剧场容易等很久；") +
                        t("关掉只影响思考过程，不影响人设。仅 DeepSeek 接口生效。"),
                    style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                )
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("off" to "关", "low" to "低", "high" to "高").forEach { (mode, label) ->
                        if (thinkingMode == mode) {
                            Button(
                                onClick = { thinkingMode = mode },
                                colors = ButtonDefaults.buttonColors(containerColor = Palette.Accent),
                            ) { Text(t(label)) }
                        } else {
                            OutlinedButton(onClick = { thinkingMode = mode }) { Text(t(label)) }
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
                SwitchRow(
                    t("回复温度"),
                    if (tempOn) "越高越发散，越低越稳：${"%.1f".format(temp)}"
                    else t("用服务商默认；打开可自己调"),
                    tempOn,
                ) { tempOn = it }
                if (tempOn) {
                    Slider(
                        value = temp, onValueChange = { temp = it },
                        valueRange = 0f..2f, steps = 19,
                    )
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    t("密钥只存本机，不随备份导出；列表里只显示已填和掩码。"),
                    style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                )
            }
            formError?.let {
                Spacer(Modifier.height(12.dp))
                Text(
                    t(it),
                    style = MaterialTheme.typography.bodyMedium,
                    color = Palette.Danger,
                )
            }
        }
        if (initial == null) {
            item {
                Text(
                    t("保存后，回到这套配置点「编辑」，就能拉取接口的模型列表点选填入；") +
                        t("也可以现在直接手填模型名。"),
                    style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
                )
            }
        } else {
            item {
                PaperCard {
                    Text(t("从接口拉取模型"), style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        if (savedConfigChanged) {
                            t("接口地址或密钥改过了，先保存再拉取，拉到的才是新接口的列表。")
                        } else {
                            t("按已保存的地址和密钥拉取，点一个模型名就填进上面的模型名。")
                        },
                        style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
                    )
                    Spacer(Modifier.height(10.dp))
                    OutlinedButton(
                        onClick = { fetchModels() },
                        enabled = !fetching && !saving && !savedConfigChanged,
                    ) { Text(if (fetching) t("正在拉取…") else t("拉取模型列表")) }
                    fetchError?.let {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            t(it),
                            style = MaterialTheme.typography.bodyMedium,
                            color = Palette.Danger,
                        )
                    }
                    if (fetchedOnce && fetchedModels.isNotEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            t("点选填入："),
                            style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                        )
                    }
                }
            }
            items(fetchedModels, key = { it }) { modelName ->
                PaperCard(
                    onClick = {
                        model = modelName
                        formError = null
                        showMessage("已填入模型 $modelName，记得点保存。")
                    }
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            modelName,
                            style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier.weight(1f),
                        )
                        if (modelName == model.trim()) {
                            Text(
                                t("已填入 ✓"),
                                style = MaterialTheme.typography.bodySmall,
                                color = Palette.Accent,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                }
            }
        }
        item {
            Button(
                onClick = { save() },
                enabled = !saving && !fetching,
                modifier = Modifier.fillMaxWidth().height(52.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Palette.Accent),
            ) {
                Text(
                    when {
                        saving -> t("正在保存…")
                        initial == null -> t("新增配置")
                        else -> t("保存修改")
                    }
                )
            }
            Spacer(Modifier.height(10.dp))
            OutlinedButton(
                onClick = onCancel,
                enabled = !saving,
                modifier = Modifier.fillMaxWidth().height(52.dp),
            ) { Text(t("取消")) }
            Spacer(Modifier.height(32.dp))
        }
    }
}

/**
 * 分角色导出 / 导入（0.0.17 起统一放在数据与备份页）：
 * 导出只带选中的一位（聊天、记忆、世界书等都跟着她），
 * 导入把文件里的那一位作为新角色加入，不覆盖现有角色和全局设置。
 */
@Composable
private fun CharacterTransferCard(
    characters: List<CharacterItem>,
    showMessage: (String) -> Unit,
    onCharacterImported: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var selectedId by remember(characters) {
        mutableStateOf(characters.firstOrNull()?.id ?: -1L)
    }
    val character = characters.firstOrNull { it.id == selectedId }
        ?: characters.firstOrNull()
    var exporting by remember { mutableStateOf(false) }
    var importing by remember { mutableStateOf(false) }
    var pendingImport by remember { mutableStateOf<JSONObject?>(null) }
    var pendingImportName by remember { mutableStateOf("") }
    // D批口令加密：导出先选不加密/设口令，口令只暂存到写完文件就清；
    // 导入遇到加密信封先弹口令框，解开前不进确认导入。
    var showExportEncryption by remember { mutableStateOf(false) }
    var exportPassword by remember { mutableStateOf<String?>(null) }
    var pendingEncryptedImport by remember { mutableStateOf<JSONObject?>(null) }
    var importPasswordError by remember { mutableStateOf<String?>(null) }
    var unlocking by remember { mutableStateOf(false) }

    val exportCreator = rememberSafeFileCreator(
        showMessage,
        onCreated = { uri ->
            val password = exportPassword
            exportPassword = null
            scope.launch {
                runCatching {
                    val (file, skipped) =
                        Api.exportCharacterBackup(character?.id ?: error(t("还没有角色")))
                    // 加密与大 JSON 序列化移后台，不卡主线程（B批/D批）。
                    val text = withContext(Dispatchers.IO) {
                        encryptBackupTextIfNeeded(file, password)
                    }
                    writeUriTextSafely(context, uri, text)
                    skipped
                }.onSuccess { skipped ->
                    showMessage(
                        t("已导出") + (character?.name ?: t("这一位")) +
                            (if (password != null) t("（已用口令加密，导入时要输口令，忘了就打不开了）。") else "。") +
                            t("这个文件只带TA一位，导入时会作为新角色加入。") +
                            if (skipped > 0) "但有 $skipped 项数据未能包含进备份，详情见运行日志。" else ""
                    )
                }.onFailure {
                    showMessage(friendlyError(it, t("导出失败，再试一次。")))
                }
                exporting = false
            }
        },
        onCancelled = {
            exporting = false
            exportPassword = null
        },
    )
    val importPicker = rememberSafeFilePicker(showMessage) { uri ->
        if (importing || exporting) return@rememberSafeFilePicker
        importing = true
        scope.launch {
            runCatching {
                val text = readUriTextBounded(
                    context, uri,
                    maxBytes = MAX_BACKUP_BYTES,
                    tooLargeMessage = t("这个文件太大了（超过 50MB），不像单角色导出文件。请重新选一个。"),
                )
                withContext(Dispatchers.IO) {
                    val parsed = runCatching {
                        JSONObject(text.trim().trimStart('\uFEFF'))
                    }.getOrElse {
                        throw IllegalArgumentException(
                            t("这个文件读不出来，请选择从这里导出的单角色文件。")
                        )
                    }
                    // 加密信封先弹口令框（name=null 标记），解开后再验形状；
                    // 旧明文照常直接验。
                    if (BackupCrypto.isEncryptedBackup(parsed)) {
                        parsed to null
                    } else {
                        val name = Api.characterBackupName(parsed)
                        if (name.isBlank()) {
                            throw IllegalArgumentException(
                                t("这不是单角色导出文件。请选择从这里导出的那一位角色文件；") +
                                    t("全量备份请用上面的「导入备份」。")
                            )
                        }
                        parsed to name
                    }
                }
            }.onSuccess { (file, name) ->
                if (name == null) {
                    pendingEncryptedImport = file
                    importPasswordError = null
                } else {
                    pendingImport = file
                    pendingImportName = name
                }
            }.onFailure {
                showMessage(friendlyError(it, t("这个文件读不出来，请重新选一个。")))
            }
            importing = false
        }
    }

    PaperCard {
        Text(t("分角色导出 / 导入"), style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(6.dp))
        Text(
            t("只导出选中的一位，连同TA的聊天、记忆、世界书和日记，导出时可以选不加密或设口令加密；") +
                t("也可以把之前导出的单角色文件带回来，会作为新角色加入，不会覆盖现有的角色。"),
            style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
        )
        if (characters.isNotEmpty()) {
            Spacer(Modifier.height(12.dp))
            ChoiceChips(
                characters.map { it.name },
                character?.name ?: "",
            ) { name ->
                characters.firstOrNull { it.name == name }?.let { selectedId = it.id }
            }
        }
        Spacer(Modifier.height(14.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(
                onClick = {
                    if (exporting || importing) return@Button
                    // 先选不加密/设口令（D批），选完再打开保存选择器。
                    showExportEncryption = true
                },
                enabled = !exporting && !importing && character != null,
                colors = ButtonDefaults.buttonColors(containerColor = Palette.Accent),
            ) { Text(if (exporting) t("正在导出…") else t("导出这一位")) }
            OutlinedButton(
                onClick = { if (!exporting && !importing) importPicker() },
                enabled = !exporting && !importing,
            ) { Text(if (importing) t("正在读取…") else t("导入一位角色")) }
        }
    }

    BackupEncryptionDialogs(
        exportTitle = "导出「${character?.name ?: t("这一位")}」",
        showExportEncryption = showExportEncryption,
        onDismissExportEncryption = { showExportEncryption = false },
        onChooseExportEncryption = { password ->
            showExportEncryption = false
            exportPassword = password
            exporting = true
            val safeName = (character?.name ?: t("角色"))
                .replace(Regex("[\\\\/:*?\"<>|\\s]+"), "")
                .ifBlank { t("角色") }
            val date = SimpleDateFormat("yyyy-MM-dd", Locale.CHINA).format(Date())
            exportCreator("tazai-$safeName-$date.json")
        },
        showImportPassword = pendingEncryptedImport != null,
        importPasswordError = importPasswordError,
        unlocking = unlocking,
        onDismissImportPassword = {
            pendingEncryptedImport = null
            importPasswordError = null
        },
        onSubmitImportPassword = { password ->
            val envelope = pendingEncryptedImport
            if (envelope != null && !unlocking) {
                unlocking = true
                importPasswordError = null
                scope.launch {
                    // 解密+验形状都在后台；错口令只报错、弹窗不关，
                    // 没解开之前绝不导入，也不碰现有数据。
                    runCatching {
                        withContext(Dispatchers.IO) {
                            val plain = decryptBackupWithPassword(envelope, password)
                            val name = Api.characterBackupName(plain)
                            if (name.isBlank()) {
                                throw IllegalArgumentException(
                                    t("这不是单角色导出文件。请选择从这里导出的那一位角色文件；") +
                                        t("全量备份请用上面的「导入备份」。")
                                )
                            }
                            plain to name
                        }
                    }.onSuccess { (file, name) ->
                        pendingEncryptedImport = null
                        pendingImport = file
                        pendingImportName = name
                    }.onFailure {
                        importPasswordError = backupUnlockErrorText(it)
                    }
                    unlocking = false
                }
            }
        },
    )

    pendingImport?.let { file ->
        ConfirmDialog(
            title = "导入「$pendingImportName」？",
            text = t("TA会作为一位新角色加入，聊天、记忆和世界书一起带回来；") +
                t("不会覆盖现有的角色，也不会改你的模型和全局设置。"),
            confirmLabel = t("导入"),
            onDismiss = { if (!importing) pendingImport = null },
            onConfirm = {
                if (importing) return@ConfirmDialog
                importing = true
                scope.launch {
                    runCatching { Api.importCharacterBackup(file) }
                        .onSuccess { (name, skipped) ->
                            pendingImport = null
                            showMessage(
                                "「$name」带回来了，去对话列表里就能找到TA。" +
                                    if (skipped > 0) "有 $skipped 项无效数据被跳过。" else ""
                            )
                            // 先刷新角色列表，再后台记日志：
                            // 记日志慢也不能挡住新角色出现在列表里。
                            // 只记成败，不记角色名字和文件内容。
                            onCharacterImported()
                            Api.logEventAsync(
                                "character_import_success",
                                t("单角色备份导入成功（新增 1 位角色）"),
                            )
                        }
                        .onFailure {
                            val message =
                                friendlyError(it, t("导入失败，请确认这是单角色导出文件。"))
                            showMessage(message + t("已选的文件还在，可以再试一次。"))
                            Api.logEventAsync(
                                "character_import_failed",
                                "单角色备份导入失败：$message",
                            )
                        }
                    importing = false
                }
            },
        )
    }
}


/** 导出文本：设了口令就加密成信封，没设就明文（D批）。在后台线程调用。 */
private fun encryptBackupTextIfNeeded(backup: JSONObject, password: String?): String {
    if (password == null) return backup.toString()
    val chars = password.toCharArray()
    try {
        return BackupCrypto.encryptBackup(backup, chars).toString()
    } finally {
        chars.fill('\u0000')
    }
}

/** 解密加密信封（D批）。在后台线程调用；错口令抛中文报错，不产生部分结果。 */
private fun decryptBackupWithPassword(envelope: JSONObject, password: String): JSONObject {
    val chars = password.toCharArray()
    try {
        return BackupCrypto.decryptBackup(envelope, chars)
    } finally {
        chars.fill('\u0000')
    }
}

/** 打开加密备份失败的提示：中文报错原样，其余走通用翻译。 */
private fun backupUnlockErrorText(e: Throwable): String =
    (e as? IllegalArgumentException)?.message?.takeIf { it.isNotBlank() }
        ?: friendlyError(e, t("这份加密备份打不开，请确认口令后再试。"))

/** 验全量备份形状，返回角色数；形状不对抛中文报错（明文/解密后共用）。 */
private fun validateFullBackup(parsed: JSONObject): Int {
    // 单角色文件误入全量入口（0.1.17）：它形状和全量备份几乎一样，
    // 不拦的话覆盖恢复会把其他 TA 全清掉。指到对的入口去。
    if (parsed.optString("export_scope").trim()
            .equals("character", ignoreCase = true)
    ) {
        throw IllegalArgumentException(
            t("这是单角色导出文件，不能从这里恢复。请用下面「分角色导出 / 导入」") +
                t("里的「导入一位角色」，TA 会作为新角色加入，不会动现有的角色。")
        )
    }
    if (parsed.optString("app") != "tazai") {
        throw IllegalArgumentException(t("这不是《朝守暮候》的备份文件，没法导入。"))
    }
    if (parsed.optInt("backup_version", -1) != 1) {
        throw IllegalArgumentException(t("备份版本不支持，请用当前版本重新导出。"))
    }
    val characters = parsed.optJSONArray("characters")
        ?: throw IllegalArgumentException(t("备份里没有角色数据，文件可能损坏。"))
    return characters.length()
}

/**
 * 数据与备份：导出为 JSON 文件（密钥不进备份，可选口令加密），
 * 导入可选合并或覆盖恢复。导入成功后经 onImported 刷新角色列表。
 */
@Composable
fun DataScreen(
    section: String = "",
    characters: List<CharacterItem>,
    onBack: () -> Unit,
    showMessage: (String) -> Unit,
    onImported: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var exporting by remember { mutableStateOf(false) }
    var importing by remember { mutableStateOf(false) }
    var pendingImport by remember { mutableStateOf<JSONObject?>(null) }
    var pendingImportCount by remember { mutableStateOf(0) }
    var confirmReplace by remember { mutableStateOf(false) }
    // D批口令加密：与单角色同一套，口令只暂存到写完/解开就清。
    var showExportEncryption by remember { mutableStateOf(false) }
    var exportPassword by remember { mutableStateOf<String?>(null) }
    var pendingEncryptedImport by remember { mutableStateOf<JSONObject?>(null) }
    var importPasswordError by remember { mutableStateOf<String?>(null) }
    var unlocking by remember { mutableStateOf(false) }

    // CreateDocument 恢复 application/json：部分荣耀机型对通配 mime
    // 匹配不稳定，会误报没有文件管理器；备份本身就是 JSON 文件。
    val exportLauncher = rememberSafeFileCreator(
        showMessage,
        onCreated = { uri ->
        // 选好位置后再取备份数据并写文件：不在打开选择器前长时间异步等待
        // 再 launch（页面状态变化时 launch 容易抛异常），也不把整份备份
        // 一直攥在内存里等用户选位置。
        val password = exportPassword
        exportPassword = null
        scope.launch {
            runCatching {
                val backup = Api.exportBackup()
                // 紧凑格式写出：不做缩进美化，省内存、文件也更小。
                // 加密与大 JSON 序列化移后台，不卡主线程（B批/D批）。
                val text = withContext(Dispatchers.IO) {
                    encryptBackupTextIfNeeded(backup, password)
                }
                writeUriTextSafely(context, uri, text)
                backupSkippedCount(backup) to backupMarkedIncomplete(backup)
            }.onSuccess { (skipped, incomplete) ->
                val nowText = java.text.SimpleDateFormat(
                    "yyyy-MM-dd HH:mm", java.util.Locale.CHINA
                ).format(java.util.Date())
                context.getSharedPreferences(
                    "tazai_ui", android.content.Context.MODE_PRIVATE
                ).edit().putString("last_backup_at", nowText).apply()
                showMessage(
                    (if (password != null) {
                        t("备份已加密导出，导入时要输口令，忘了就打不开了。")
                    } else {
                        t("备份已导出。")
                    }) + t("密钥不在备份里，换手机后要重新填。") + when {
                        skipped > 0 -> "但有 $skipped 项数据未能包含进备份，详情见运行日志。"
                        incomplete -> t("但备份可能不完整，详情见运行日志。")
                        else -> ""
                    }
                )
            }.onFailure {
                showMessage(
                    friendlyError(it, t("备份导出失败，再试一次。"))
                )
            }
            exporting = false
        }
        },
        onCancelled = {
            exporting = false
            exportPassword = null
        },
    )

    fun doImport(backup: JSONObject, mode: String) {
        if (importing) return
        importing = true
        scope.launch {
            val modeLabel = if (mode == "replace") t("覆盖恢复") else t("合并导入")
            var failureMessage: String? = null
            val result = runCatching { Api.importBackup(backup, mode) }
            result
                .onSuccess { imported ->
                    pendingImport = null
                    val skippedNote =
                        if (imported.skippedCount > 0) {
                            "有 ${imported.skippedCount} 项无效数据被跳过。"
                        } else ""
                    showMessage(
                        (if (mode == "replace") {
                            "恢复完成，带回了 ${imported.importedCharacters} 位角色。"
                        } else {
                            "合并导入完成，带回了 ${imported.importedCharacters} 位角色。"
                        }) + skippedNote
                    )
                    // 导入成功立刻刷新角色列表，不等记日志。
                    onImported()
                }
                .onFailure {
                    // 失败保留已选备份，可以换一种方式或直接重试，不用重选文件。
                    val message =
                        friendlyError(it, t("导入失败，请确认这是《朝守暮候》的备份文件。"))
                    failureMessage = message
                    showMessage(message + t("已选的备份还在，可以再试一次。"))
                }
            importing = false
            // 成功/失败都记一笔运行日志，方便事后排查。后台记：
            // 不等它写完才放行，用户立刻切页也不会把这条取消掉；
            // 内部吞错并脱敏，记不上也不影响导入结果。
            // 只记方式和人数，不记备份内容、角色名字。
            val imported = result.getOrNull()
            if (imported != null) {
                Api.logEventAsync(
                    "backup_import_success",
                    "备份导入成功（$modeLabel，带回 ${imported.importedCharacters} 位角色，" +
                        "跳过 ${imported.skippedCount} 项）",
                )
            } else {
                Api.logEventAsync(
                    "backup_import_failed",
                    "备份导入失败（$modeLabel）：${failureMessage ?: t("导入失败。")}",
                )
            }
        }
    }

    val importLauncher = rememberSafeFilePicker(showMessage) { uri ->
        if (importing) return@rememberSafeFilePicker
        importing = true
        scope.launch {
            runCatching {
                val text = readUriTextBounded(
                    context, uri,
                    maxBytes = MAX_BACKUP_BYTES,
                    tooLargeMessage = t("这个备份文件太大了（超过 50MB），请确认选对了文件。"),
                )
                withContext(Dispatchers.IO) {
                    val parsed = runCatching {
                        JSONObject(text.trim().trimStart('\uFEFF'))
                    }.getOrElse {
                        throw IllegalArgumentException(
                            t("这个文件读不出来，请确认是《朝守暮候》的备份 JSON。")
                        )
                    }
                    // 加密信封先弹口令框（count=-1 标记），解开后再验形状；
                    // 旧明文先在本地验备份形状，选错文件立刻中文提示。
                    if (BackupCrypto.isEncryptedBackup(parsed)) {
                        parsed to -1
                    } else {
                        parsed to validateFullBackup(parsed)
                    }
                }
            }.onSuccess { (backup, count) ->
                if (count < 0) {
                    pendingEncryptedImport = backup
                    importPasswordError = null
                } else {
                    pendingImport = backup
                    pendingImportCount = count
                }
            }
                .onFailure {
                    // 选错文件/文件损坏也算导入失败，同样记一笔
                    // （只记原因，不记文件名和文件内容）。
                    val message =
                        friendlyError(it, t("这个文件读不出来，请确认是备份 JSON。"))
                    showMessage(message)
                    Api.logEventAsync(
                        "backup_import_failed",
                        "备份导入失败（读取备份文件）：$message",
                    )
                }
            importing = false
        }
    }

    // 分区落点首帧直达（0.1.17），不动画滚。
    val dataTargetIndex = when (section) {
        "full" -> 1; "character" -> 2; "encryption" -> 3; "usage" -> 4
        else -> 0
    }
    val dataListState = key(section) {
        androidx.compose.foundation.lazy.rememberLazyListState(
            initialFirstVisibleItemIndex = dataTargetIndex,
        )
    }
    var lastBackupAt by remember {
        mutableStateOf(
            context.getSharedPreferences("tazai_ui", android.content.Context.MODE_PRIVATE)
                .getString("last_backup_at", "") ?: ""
        )
    }
    LazyColumn(
        state = dataListState,
        modifier = Modifier.fillMaxSize().padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            ScreenHeader(t("数据与备份"), t("全部在本机，不经过任何服务器（模型接口除外）"), onBack)
            Text(
                t("角色、聊天、记忆、世界书都存在这台手机的本地数据库里。覆盖安装新版本不会丢数据；") +
                    t("系统自动备份已关闭，整库和密钥都不会随系统备份带走，换手机或重装前先手动导出备份。"),
                style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
            )
        }
        item {
            SettingsSectionCard(
                t("全量备份"), t("把所有 TA、对话、记忆和设置打包成一个文件，自己保管"),
                highlighted = section == "full",
            ) {
                Text(
                    t("上次备份：${lastBackupAt.ifBlank { t("尚未备份") }}"),
                    style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    t("模型密钥不进备份文件（加密也不带），恢复后要重新填。"),
                    style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                )
                Spacer(Modifier.height(12.dp))
                Button(
                    onClick = {
                        if (exporting || importing) return@Button
                        showExportEncryption = true
                    },
                    enabled = !exporting && !importing,
                    colors = ButtonDefaults.buttonColors(containerColor = Palette.Accent),
                ) { Text(if (exporting) t("正在导出…") else t("立即备份")) }
                Spacer(Modifier.height(8.dp))
                OutlinedButton(
                    onClick = { if (!exporting && !importing) importLauncher() },
                    enabled = !exporting && !importing,
                ) { Text(if (importing) t("正在导入…") else t("从备份恢复")) }
                Text(
                    t("合并导入把备份里的角色加进来，不动现有的；覆盖恢复用备份替换现在的一切。"),
                    style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                )
            }
        }
        item {
            SettingsSectionCard(
                t("分角色导出"), t("只导出一个 TA 的资料与记忆，不影响其他 TA"),
                highlighted = section == "character",
            ) {
                CharacterTransferCard(characters, showMessage, onImported)
            }
        }
        item {
            SettingsSectionCard(
                t("备份加密"), t("给备份文件加密，恢复时需要输入备份密码，忘了无法找回"),
                highlighted = section == "encryption",
            ) {
                Text(
                    t("导出时可选不加密或设口令加密；加密备份导入时先输口令，错口令不会动现有数据。"),
                    style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
                )
                Spacer(Modifier.height(12.dp))
                Button(
                    onClick = {
                        if (exporting || importing) return@Button
                        showExportEncryption = true
                    },
                    enabled = !exporting && !importing,
                    colors = ButtonDefaults.buttonColors(containerColor = Palette.Accent),
                ) { Text(t("导出并选择加密")) }
            }
        }
        item {
            SettingsSectionCard(
                t("占用总览"), t("清理只清聊天，记忆、日记和关系不受影响"),
                highlighted = section == "usage",
            ) {
                DataUsageCard(characters, showMessage)
            }
            Spacer(Modifier.height(32.dp))
        }
    }

    BackupEncryptionDialogs(
        exportTitle = t("导出备份"),
        showExportEncryption = showExportEncryption,
        onDismissExportEncryption = { showExportEncryption = false },
        onChooseExportEncryption = { password ->
            showExportEncryption = false
            exportPassword = password
            exporting = true
            val date = SimpleDateFormat("yyyy-MM-dd", Locale.CHINA).format(Date())
            // 选完加密方式立刻打开保存选择器；launch 失败把状态复位，
            // 不能卡在「导出中」，更不能闪退。
            exportLauncher("tazai-backup-$date.json")
        },
        showImportPassword = pendingEncryptedImport != null,
        importPasswordError = importPasswordError,
        unlocking = unlocking,
        onDismissImportPassword = {
            pendingEncryptedImport = null
            importPasswordError = null
        },
        onSubmitImportPassword = { password ->
            val envelope = pendingEncryptedImport
            if (envelope != null && !unlocking) {
                unlocking = true
                importPasswordError = null
                scope.launch {
                    // 解密+验形状都在后台；错口令只报错、弹窗不关，
                    // 没解开之前绝不导入，也不碰现有数据。
                    runCatching {
                        withContext(Dispatchers.IO) {
                            val plain = decryptBackupWithPassword(envelope, password)
                            plain to validateFullBackup(plain)
                        }
                    }.onSuccess { (backup, count) ->
                        pendingEncryptedImport = null
                        pendingImport = backup
                        pendingImportCount = count
                    }.onFailure {
                        importPasswordError = backupUnlockErrorText(it)
                        Api.logEventAsync(
                            "backup_import_failed",
                            "备份导入失败（打开加密备份）：${importPasswordError ?: t("口令不对。")}",
                        )
                    }
                    unlocking = false
                }
            }
        },
    )

    pendingImport?.let { backup ->
        ThemedDialog(
            title = t("导入备份"),
            onDismiss = { if (!importing) pendingImport = null },
            content = {
                Column {
                    Text(
                        t("这份备份里有 $pendingImportCount 位角色。想怎么导入？"),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Spacer(Modifier.height(16.dp))
                    Button(
                        onClick = { doImport(backup, "merge") },
                        enabled = !importing,
                        modifier = Modifier.fillMaxWidth().height(48.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Palette.Accent),
                    ) { Text(t("合并导入（保留现有角色）")) }
                    Spacer(Modifier.height(10.dp))
                    OutlinedButton(
                        onClick = { confirmReplace = true },
                        enabled = !importing,
                        modifier = Modifier.fillMaxWidth().height(48.dp),
                    ) { Text(t("覆盖恢复（替换现在的一切）"), color = Palette.Danger) }
                }
            },
            buttons = {
                OutlinedButton(
                    onClick = { pendingImport = null },
                    enabled = !importing,
                    modifier = Modifier.fillMaxWidth().height(46.dp),
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.outlinedButtonColors(
                        containerColor = Palette.AccentSoft,
                        contentColor = Palette.Ink,
                    ),
                    border = null,
                ) { Text(t("取消")) }
            },
        )
    }

    if (confirmReplace) {
        ConfirmDialog(
            title = t("真的要覆盖恢复？"),
            text = t("现在这台手机上的全部角色、聊天、记忆和世界书都会被备份内容替换，删掉的找不回来。建议先导出一份当前备份再继续。"),
            confirmLabel = t("覆盖恢复"),
            danger = true,
            onDismiss = { confirmReplace = false },
            onConfirm = {
                confirmReplace = false
                pendingImport?.let { doImport(it, "replace") }
            },
        )
    }
}

/**
 * 运行日志（「我」→运行日志）：GET /logs 显示全文，可刷新、
 * 导出为 tazai-log.txt、清空（清空前弹确认）。
 * 导出复用全局文件创建器（rememberSafeFileCreator），和备份导出同一条路；
 * 选好位置后再拉最新日志写入，不把旧内容导出出去。
 * 显示与导出拿到的都是 Api.logs() 脱敏后的文本，密钥形状的内容
 * 不会原样出现在页面上或导出文件里。
 */
@Composable
fun LogsScreen(
    section: String = "",
    onBack: () -> Unit,
    showMessage: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var logText by remember { mutableStateOf<String?>(null) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var refreshing by remember { mutableStateOf(false) }
    var exporting by remember { mutableStateOf(false) }
    var clearing by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }
    val busy = refreshing || exporting || clearing

    suspend fun refreshLogs() {
        if (refreshing) return
        refreshing = true
        runCatching { Api.logs() }
            .onSuccess {
                logText = it
                loadError = null
            }
            .onFailure {
                // 刷新失败保留已显示的旧日志，只提示，不把页面清空。
                loadError = friendlyError(it, t("日志读取失败，再试一次。"))
                if (logText != null) showMessage(loadError ?: t("日志读取失败，再试一次。"))
            }
        refreshing = false
    }

    LaunchedEffect(Unit) { refreshLogs() }

    val exportLauncher = rememberSafeFileCreator(
        showMessage,
        onCreated = { uri ->
            scope.launch {
                runCatching {
                    val text = Api.logs()
                    logText = text
                    loadError = null
                    writeUriTextSafely(context, uri, text)
                    text
                }.onSuccess { text ->
                    showMessage(
                        if (text.isBlank()) t("日志已导出（当前没有日志内容）。")
                        else t("日志已导出。")
                    )
                }.onFailure {
                    showMessage(friendlyError(it, t("日志导出失败，再试一次。")))
                }
                exporting = false
            }
        },
        onCancelled = { exporting = false },
    )

    var logFilter by remember { mutableStateOf(t("全部")) }
    val shownLog = remember(logText, logFilter) {
        val text = logText.orEmpty()
        when (logFilter) {
            "错误" -> text.lines().filter {
                it.contains("ERROR") || it.contains("WARN") || it.contains("失败")
            }.joinToString("\n")
            "模型请求" -> text.lines().filter {
                it.contains("model") || it.contains("模型")
            }.joinToString("\n")
            else -> text
        }
    }
    // 分区落点首帧直达（0.1.17），不动画滚。
    val logListState = key(section) {
        androidx.compose.foundation.lazy.rememberLazyListState(
            initialFirstVisibleItemIndex = if (section == "export") 2 else 0,
        )
    }
    LazyColumn(
        state = logListState,
        modifier = Modifier.fillMaxSize().padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            ScreenHeader(t("运行日志"), t("出问题时先看这里；反馈问题时把日志导出发过来"), onBack)
        }
        item {
            SettingsSectionCard(
                t("查看日志"), t("只记关键事件，不记对话内容和密钥"),
                highlighted = section == "view",
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("全部", "错误", "模型请求").forEach { f ->
                        if (logFilter == f || logFilter == t(f)) {
                            Button(
                                onClick = { logFilter = f },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = Palette.Accent),
                            ) { Text(t(f)) }
                        } else {
                            OutlinedButton(onClick = { logFilter = f }) { Text(t(f)) }
                        }
                    }
                    Spacer(Modifier.weight(1f))
                    OutlinedButton(
                        onClick = { scope.launch { refreshLogs() } },
                        enabled = !busy,
                    ) { Text(if (refreshing) t("刷新中…") else t("刷新")) }
                }
                Spacer(Modifier.height(10.dp))
                when {
                    logText == null && loadError == null -> LoadingRow(t("正在读取日志…"))
                    logText == null -> {
                        Text(t(loadError ?: t("日志读取失败，再试一次。")),
                            style = MaterialTheme.typography.bodyMedium, color = Palette.Danger)
                        Spacer(Modifier.height(10.dp))
                        OutlinedButton(
                            onClick = { scope.launch { refreshLogs() } },
                            enabled = !busy,
                        ) { Text(t("重试")) }
                    }
                    shownLog.isBlank() -> Text(
                        if (logText.isNullOrBlank()) t("暂无日志，应用运行后关键事件会记在这里。")
                        else t("这一类暂时没有记录。"),
                        style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
                    )
                    else -> SelectionContainer {
                        Text(
                            shownLog,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = Palette.Ink,
                        )
                    }
                }
            }
        }
        item {
            SettingsSectionCard(
                t("导出与清理"), t("导出的日志不含对话内容和密钥"),
                highlighted = section == "export",
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            if (busy) return@Button
                            exporting = true
                            exportLauncher("tazai-log.txt")
                        },
                        enabled = !busy,
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(containerColor = Palette.Accent),
                    ) { Text(if (exporting) t("导出中…") else t("导出日志")) }
                    OutlinedButton(
                        onClick = { confirmClear = true },
                        enabled = !busy && !logText.isNullOrBlank(),
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(
                            if (clearing) t("清空中…") else t("清空日志"),
                            color = Palette.Danger,
                        )
                    }
                }
            }
            Spacer(Modifier.height(32.dp))
        }
    }

    if (confirmClear) {
        ConfirmDialog(
            title = t("清空运行日志？"),
            text = t("清空后这些记录就找不回来了。如果正要排查问题，建议先导出一份再清空。"),
            confirmLabel = t("清空"),
            danger = true,
            onDismiss = { confirmClear = false },
            onConfirm = {
                confirmClear = false
                if (busy) return@ConfirmDialog
                clearing = true
                scope.launch {
                    runCatching { Api.clearLogs() }
                        .onSuccess {
                            logText = ""
                            loadError = null
                            showMessage(t("日志已清空。"))
                        }
                        .onFailure {
                            showMessage(friendlyError(it, t("清空失败，再试一次。")))
                        }
                    clearing = false
                }
            },
        )
    }
}

/** 天气查询时间人话：ISO 时间戳转「今天 10:32」一类，读不出原样截断。 */
private fun weatherTimeLabel(iso: String): String {
    return runCatching {
        val instant = java.time.Instant.parse(iso)
        val local = instant.atZone(java.time.ZoneId.systemDefault())
        val today = java.time.LocalDate.now()
        val day = when (local.toLocalDate()) {
            today -> t("今天")
            today.minusDays(1) -> t("昨天")
            else -> t("${local.monthValue}月${local.dayOfMonth}日")
        }
        day + " " + String.format("%02d:%02d", local.hour, local.minute)
    }.getOrDefault(iso.take(16))
}
