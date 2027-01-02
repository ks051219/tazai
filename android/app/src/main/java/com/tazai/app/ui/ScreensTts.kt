package com.tazai.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.tazai.app.data.Api
import com.tazai.app.data.Tts
import com.tazai.app.data.friendlyError
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * TA 的声音（0.4.0 TTS）：选服务商、填地址/密钥/模型/默认音色、
 * 定语音频率。密钥只存本机、不随备份导出（同模型密钥）。
 * 每位 TA 的专属音色在角色资料「基本」里绑，空用这里的默认音色。
 * 费用由服务商按字数收，页面明示口径；合成失败降级纯文字。
 */

private data class TtsProviderInfo(
    val key: String,
    val label: String,
    val hint: String,
    val defaultBase: String,
    val defaultModel: String,
    val defaultVoice: String,
    val modelLabel: String,
    val voiceHint: String,
    val cost: String,
)

private val TTS_PROVIDERS = listOf(
    TtsProviderInfo(
        key = "volcano",
        label = "火山豆包（推荐）",
        hint = "中文自然、便宜。去火山引擎控制台开通豆包语音合成，创建 API Key 粘进来；旧版控制台还要填 AppID。",
        defaultBase = "https://openspeech.bytedance.com/api/v3/tts/unidirectional",
        defaultModel = "seed-tts-2.0",
        defaultVoice = "zh_female_vv_uranus_bigtts",
        modelLabel = "资源 ID（模型）",
        voiceHint = "比如 zh_female_vv_uranus_bigtts，在火山音色列表里挑",
        cost = "火山豆包约 0.3 元/千中文字（以服务商账单为准），一条短语音通常不到一分钱。",
    ),
    TtsProviderInfo(
        key = "fish",
        label = "Fish Audio",
        hint = "音色库丰富、可克隆。去 fish.audio 创建 API Key，音色 ID 在音色库里复制。",
        defaultBase = "https://api.fish.audio",
        defaultModel = "s3-pro",
        defaultVoice = "",
        modelLabel = "模型",
        voiceHint = "填 Fish 音色库里的音色 ID（reference_id），必填",
        cost = "Fish Audio 按用量收费（以服务商账单为准），先充小额试试。",
    ),
    TtsProviderInfo(
        key = "minimax",
        label = "MiniMax",
        hint = "海螺语音。去 MiniMax 开放平台创建 API Key；旧账号还要填 GroupId。",
        defaultBase = "https://api.minimaxi.com",
        defaultModel = "speech-02-turbo",
        defaultVoice = "female-shaonv",
        modelLabel = "模型",
        voiceHint = "比如 female-shaonv，也可填克隆音色的 ID",
        cost = "MiniMax 按字数收费（以服务商账单为准），先充小额试试。",
    ),
    TtsProviderInfo(
        key = "openai",
        label = "自定义（OpenAI 兼容）",
        hint = "任何兼容 OpenAI /audio/speech 的服务都能接，填它的地址、模型和音色名。",
        defaultBase = "https://api.openai.com/v1",
        defaultModel = "tts-1",
        defaultVoice = "alloy",
        modelLabel = "模型",
        voiceHint = "比如 alloy，按服务商给的音色名填",
        cost = "费用由你填的服务商收（以服务商账单为准）。",
    ),
)

private val TTS_FREQUENCIES = listOf(
    "text" to "只文字",
    "occasional" to "偶尔语音",
    "many" to "多语音",
)

@Composable
fun TtsSettingsScreen(onBack: () -> Unit, showMessage: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var provider by remember { mutableStateOf("volcano") }
    var baseUrl by remember { mutableStateOf("") }
    var appId by remember { mutableStateOf("") }
    var model by remember { mutableStateOf("") }
    var voice by remember { mutableStateOf("") }
    var frequency by remember { mutableStateOf("occasional") }
    var apiKeyInput by remember { mutableStateOf("") }
    var apiKeySet by remember { mutableStateOf(false) }
    var apiKeyMasked by remember { mutableStateOf("") }
    var loaded by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var testing by remember { mutableStateOf(false) }

    val info = TTS_PROVIDERS.first { it.key == provider }

    LaunchedEffect(Unit) {
        runCatching { Api.settings() }.onSuccess { s ->
            provider = s.ttsProvider
            baseUrl = s.ttsBaseUrl
            appId = s.ttsAppId
            model = s.ttsModel
            voice = s.ttsVoice
            frequency = s.ttsFrequency
            apiKeySet = s.ttsApiKeySet
            apiKeyMasked = s.ttsApiKeyMasked
            loaded = true
        }.onFailure { showMessage(friendlyError(it, t("语音设置加载失败。"))) }
    }

    fun save(thenTest: Boolean = false) {
        saving = true
        scope.launch {
            val fields = JSONObject()
                .put("tts_provider", provider)
                .put("tts_base_url", baseUrl.trim())
                .put("tts_app_id", appId.trim())
                .put("tts_model", model.trim())
                .put("tts_voice", voice.trim())
                .put("tts_frequency", frequency)
            // 密钥留空=不改已存的；填了才更换。
            if (apiKeyInput.isNotBlank()) fields.put("tts_api_key", apiKeyInput.trim())
            runCatching { Api.putSettings(fields) }
                .onSuccess { s ->
                    apiKeySet = s.ttsApiKeySet
                    apiKeyMasked = s.ttsApiKeyMasked
                    apiKeyInput = ""
                    showMessage(t("语音设置保存好了。"))
                    if (thenTest) {
                        testing = true
                        runCatching {
                            Tts.ensureAudio(context, s, 0, "", t("你好，我在。"))
                        }.onSuccess { file ->
                            runCatching {
                                Tts.togglePlay(file, "tts-test") { testing = false }
                            }.onFailure {
                                testing = false
                                showMessage(t("语音合成了但播放失败，文字不受影响。"))
                            }
                        }.onFailure { e ->
                            testing = false
                            showMessage(friendlyError(e, t("试听失败，检查密钥和音色。")))
                        }
                    }
                }
                .onFailure { showMessage(friendlyError(it, t("保存失败。"))) }
            saving = false
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            ScreenHeader(
                t("TA 的声音"),
                t("TA 主动找你时可能带语音；文字始终保留"),
                onBack,
            )
            Text(
                t("语音由你选的服务商合成，要读的那句话会发给服务商，费用也由服务商收。") +
                    t("密钥只保存在这台手机上、不随备份导出。没配好时全是文字，不影响聊天。"),
                style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
            )
        }
        item {
            SettingsSectionCard(t("语音频率"), t("只管 TA 主动找你时的语音；日常回复不带语音")) {
                ChoiceChips(
                    TTS_FREQUENCIES.map { it.second },
                    TTS_FREQUENCIES.first { it.first == frequency }.second,
                ) { label ->
                    frequency = TTS_FREQUENCIES.first { it.second == label }.first
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    when (frequency) {
                        "text" -> t("只文字：TA 主动找你也只发文字，不带语音。")
                        "many" -> t("多语音：TA 每次主动找你都带语音，点开就听；费用也最高。日常回复仍是文字。")
                        else -> t("偶尔语音（默认）：TA 主动找你时约三分之一带语音；日常回复是文字，不带语音按钮。")
                    },
                    style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                )
            }
        }
        item {
            SettingsSectionCard(t("服务商"), t(info.hint)) {
                ChoiceChips(
                    TTS_PROVIDERS.map { it.label },
                    info.label,
                ) { label ->
                    val picked = TTS_PROVIDERS.first { it.label == label }
                    if (picked.key != provider) {
                        provider = picked.key
                        // 换服务商时地址/模型/音色回到该家默认，免得串味；
                        // 密钥保留输入框内容，由用户决定是否更换。
                        baseUrl = ""
                        model = ""
                        voice = ""
                    }
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    t(info.cost),
                    style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                )
                LabeledField(
                    t("接口地址（留空用默认）"), baseUrl, { baseUrl = it },
                    info.defaultBase, keyboardType = KeyboardType.Uri,
                )
                if (provider == "volcano" || provider == "minimax") {
                    LabeledField(
                        if (provider == "volcano") t("AppID（旧版控制台才填）")
                        else t("GroupId（旧账号才填）"),
                        appId, { appId = it },
                        if (provider == "volcano") {
                            t("新版控制台只填 API Key，这里留空")
                        } else {
                            t("新账号只填 API Key，这里留空")
                        },
                    )
                }
                LabeledField(
                    t("语音密钥"),
                    apiKeyInput, { apiKeyInput = it },
                    if (apiKeySet) {
                        t("已填") + " $apiKeyMasked" + t("，留空不改")
                    } else {
                        t("粘贴服务商给的密钥")
                    },
                    password = true,
                )
                if (apiKeySet) {
                    Text(
                        t("密钥已填，保存在这台手机上。想换一把就填新的再保存。"),
                        style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                    )
                }
                LabeledField(
                    t(info.modelLabel) + t("（留空用默认）"), model, { model = it },
                    info.defaultModel,
                )
                LabeledField(
                    t("默认音色 ID（留空用默认）"), voice, { voice = it },
                    info.voiceHint,
                )
                Text(
                    t("每位 TA 可以有自己的声音：在角色资料「基本」里填音色 ID，空着就用这里的默认音色。"),
                    style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                )
            }
        }
        item {
            Column {
                Button(
                    onClick = { save() },
                    enabled = loaded && !saving && !testing,
                    modifier = Modifier.fillMaxWidth().height(52.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Palette.Accent),
                ) {
                    Text(
                        if (saving) t("正在保存…") else t("保存语音设置"),
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Spacer(Modifier.height(10.dp))
                OutlinedButton(
                    onClick = { save(thenTest = true) },
                    enabled = loaded && !saving && !testing,
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                ) {
                    Text(
                        if (testing) t("正在合成试听…")
                        else t("保存并试听一句（产生少量费用）"),
                    )
                }
                Spacer(Modifier.height(32.dp))
            }
        }
    }
}
