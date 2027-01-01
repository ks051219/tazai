package com.tazai.app.ui

import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import com.tazai.app.data.Api
import com.tazai.app.data.DEFAULT_BASE_URL
import com.tazai.app.data.DEFAULT_MODEL_NAME
import com.tazai.app.data.RECOMMENDED_PROVIDER_NAME
import com.tazai.app.data.friendlyError
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * 首次安装引导（0.1.16，0.2.2 配模型优化）：
 * 欢迎 → 接大模型（只给一条推荐路线 DeepSeek，地址/模型自动填、
 * 深度思考默认关，用户只粘贴密钥点测试连接；其他模型后置到
 * 「用其他模型」）→ 建第一个 TA 三选 → 完成。
 * 没密钥也能先导入角色、看手账、逛场景，进度与已填内容存草稿，
 * 回来粘贴密钥继续不用重来；提醒只在真需要模型时出现（App.kt）。
 * 存量用户不进引导。
 */

/** 朝守暮候 Logo（方形满幅：暮色到晨光、星、日、正中灯），Canvas 复刻。 */
@Composable
fun ChaoshouLogo(size: androidx.compose.ui.unit.Dp = 88.dp) {
    Canvas(Modifier.size(size).clip(RoundedCornerShape(size * 0.22f))) {
        val w = this.size.width
        val h = this.size.height
        drawRoundRect(
            brush = Brush.linearGradient(
                colors = listOf(
                    Color(0xFF2B3449), Color(0xFF5D546E), Color(0xFFB96F4B),
                    Color(0xFFDD8440), Color(0xFFE8954F),
                ),
                start = Offset(0f, 0f), end = Offset(w, h * 0.35f),
            ),
            cornerRadius = CornerRadius(w * 0.22f, w * 0.22f),
        )
        // 星（暮色侧）
        listOf(
            Triple(0.215f, 0.234f, 0.012f), Triple(0.156f, 0.449f, 0.008f),
            Triple(0.293f, 0.703f, 0.010f), Triple(0.383f, 0.383f, 0.007f),
        ).forEach { (x, y, r) ->
            drawCircle(Color(0xFFF6EAD6), radius = w * r, center = Offset(w * x, h * y))
        }
        // 日（晨光侧，带柔光晕）
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(Color(0xFFF9D976), Color(0x00F9D976)),
                center = Offset(w * 0.766f, h * 0.293f), radius = w * 0.13f,
            ),
            radius = w * 0.13f, center = Offset(w * 0.766f, h * 0.293f),
        )
        drawCircle(Color(0xFFF9D976), radius = w * 0.055f, center = Offset(w * 0.766f, h * 0.293f))
        // 正中暖灯
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(Color(0xFFFFF6DF), Color(0xFFF2B04E), Color(0x00F2B04E)),
                center = center, radius = w * 0.148f,
            ),
            radius = w * 0.148f, center = center,
        )
        drawCircle(Color(0xFFFAF1E3), radius = w * 0.0625f, center = center)
        drawCircle(Color(0xFFE8A33D), radius = w * 0.031f, center = center)
    }
}

@Composable
fun OnboardingScreen(
    onFinish: (modelReady: Boolean) -> Unit,
    onCreate: () -> Unit,
    onImportCard: () -> Unit,
    onImportPackage: () -> Unit,
    showMessage: (String) -> Unit,
) {
    val context = LocalContext.current
    val prefs = remember {
        context.getSharedPreferences("tazai_ui", android.content.Context.MODE_PRIVATE)
    }
    // 草稿（0.2.2）：中途退出/被杀进程，回来接着上一步，不用重来。
    var step by remember {
        mutableStateOf(prefs.getInt("onboarding_step", 0).coerceIn(0, 3))
    }
    var modelReady by remember {
        mutableStateOf(prefs.getBoolean("onboarding_model_ready", false))
    }
    fun goStep(next: Int) {
        step = next
        prefs.edit().putInt("onboarding_step", next).apply()
    }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 28.dp),
    ) {
        Text(
            t("第 ${step + 1} 步，共 4 步"),
            style = MaterialTheme.typography.labelMedium, color = Palette.Muted,
        )
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            repeat(4) { i ->
                Box(
                    Modifier.weight(1f).height(4.dp).clip(RoundedCornerShape(2.dp))
                        .background(if (i <= step) Palette.Accent else Palette.Line),
                )
            }
        }
        Spacer(Modifier.height(28.dp))
        when (step) {
            0 -> OnboardingWelcome { goStep(1) }
            1 -> OnboardingModel(
                onReady = {
                    modelReady = true
                    prefs.edit().putBoolean("onboarding_model_ready", true).apply()
                    goStep(2)
                },
                onSkip = { goStep(2) },
                showMessage = showMessage,
            )
            2 -> OnboardingCreate(
                onCreate = onCreate,
                onImportCard = onImportCard,
                onImportPackage = onImportPackage,
                onSkip = { goStep(3) },
            )
            else -> OnboardingDone(modelReady) { onFinish(modelReady) }
        }
        Spacer(Modifier.height(32.dp))
    }
}

@Composable
private fun OnboardingWelcome(onNext: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        ChaoshouLogo(96.dp)
        Spacer(Modifier.height(20.dp))
        Text(t("朝守暮候"), style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(6.dp))
        Text(t("守晨昏，候归来"), style = MaterialTheme.typography.titleMedium, color = Palette.Accent)
        Spacer(Modifier.height(10.dp))
        Text(
            t("TA 会记得你们，也会过自己的日子。不用一次设置完，慢慢来就好。"),
            style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
        )
    }
    Spacer(Modifier.height(24.dp))
    listOf(
        "记得重要的事" to t("小事会慢慢淡去，重要的事会一直留着，手账里都能看到。"),
        "有自己的日常" to t("TA 有自己的生活，也会按你设的频率主动来找你。"),
        "关系慢慢长" to t("性格、称呼和相处方式，都会随着相处一点点变化。"),
    ).forEach { (title, hint) ->
        PaperCard {
            Text(t(title), fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(4.dp))
            Text(t(hint), style = MaterialTheme.typography.bodyMedium, color = Palette.Muted)
        }
        Spacer(Modifier.height(10.dp))
    }
    Spacer(Modifier.height(8.dp))
    Button(
        onClick = onNext,
        modifier = Modifier.fillMaxWidth().height(52.dp),
        colors = ButtonDefaults.buttonColors(containerColor = Palette.Accent),
        shape = RoundedCornerShape(14.dp),
    ) { Text(t("开始")) }
}

@Composable
private fun OnboardingModel(
    onReady: () -> Unit,
    onSkip: () -> Unit,
    showMessage: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val prefs = remember {
        context.getSharedPreferences("tazai_ui", android.content.Context.MODE_PRIVATE)
    }
    // 草稿（0.2.2）：已选路线/地址/模型/已保存配置 id 存下来，
    // 中途去申请密钥或先跳过，回来接着填不用重来。密钥明文不进草稿，
    // 测过连接的密钥已存在配置里，回来不用再粘贴。
    var advanced by remember {
        mutableStateOf(prefs.getBoolean("onboarding_model_advanced", false))
    }
    var preset by remember {
        mutableStateOf(prefs.getString("onboarding_model_preset", RECOMMENDED_PROVIDER_NAME)
            ?: RECOMMENDED_PROVIDER_NAME)
    }
    var baseUrl by remember {
        mutableStateOf(prefs.getString("onboarding_model_base", DEFAULT_BASE_URL)
            ?: DEFAULT_BASE_URL)
    }
    var model by remember {
        mutableStateOf(prefs.getString("onboarding_model_name", DEFAULT_MODEL_NAME)
            ?: DEFAULT_MODEL_NAME)
    }
    var thinking by remember {
        mutableStateOf(prefs.getBoolean("onboarding_model_thinking", false))
    }
    var apiKey by remember { mutableStateOf("") }
    var showKey by remember { mutableStateOf(false) }
    var showGuide by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    var savedProfileId by remember {
        mutableStateOf(prefs.getLong("onboarding_model_profile_id", 0L))
    }
    fun saveDraft() {
        prefs.edit()
            .putBoolean("onboarding_model_advanced", advanced)
            .putString("onboarding_model_preset", preset)
            .putString("onboarding_model_base", baseUrl)
            .putString("onboarding_model_name", model)
            .putBoolean("onboarding_model_thinking", thinking)
            .putLong("onboarding_model_profile_id", savedProfileId)
            .apply()
    }

    if (showGuide) {
        ModelKeyGuideScreen(onBack = { showGuide = false })
        return
    }

    Text(t("先给 TA 接上大模型"), style = MaterialTheme.typography.headlineSmall,
        fontWeight = FontWeight.Bold)
    Spacer(Modifier.height(8.dp))
    Text(
        t("推荐用 DeepSeek：接口地址和模型名已经自动填好，深度思考默认关。") +
            t("你只要粘贴一把密钥，点测试连接就能聊。没有密钥也可以先跳过，") +
            t("先导入角色、看手账、逛逛场景，回来粘贴密钥接着来，不用重来。"),
        style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
    )
    Spacer(Modifier.height(16.dp))
    ModelThreeThingsCard()
    Spacer(Modifier.height(16.dp))

    if (!advanced) {
        PaperCard {
            Text(t("推荐路线 · $RECOMMENDED_PROVIDER_NAME"),
                style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(4.dp))
            Text(
                t("接口地址与模型 $DEFAULT_MODEL_NAME 已自动填好，深度思考默认关，不用你管。"),
                style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
            )
            LabeledField(t("密钥"), apiKey, { apiKey = it },
                if (savedProfileId != 0L) t("已保存过密钥，留空直接测连接")
                else t("粘贴申请到的密钥（sk- 开头）"),
                password = !showKey)
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { showKey = !showKey }) {
                    Text(if (showKey) t("隐藏密钥") else t("显示密钥"))
                }
                Spacer(Modifier.weight(1f))
                TextButton(onClick = { saveDraft(); showGuide = true }) {
                    Text(t("没有密钥？看申请教程"))
                }
            }
        }
    } else {
        Text(t("用其他模型"), style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(8.dp))
        ChoiceChips(listOf(RECOMMENDED_PROVIDER_NAME, "OpenAI", "自定义"), preset) { picked ->
            preset = picked
            when (picked) {
                RECOMMENDED_PROVIDER_NAME -> {
                    baseUrl = DEFAULT_BASE_URL; model = DEFAULT_MODEL_NAME
                }
                "OpenAI" -> { baseUrl = "https://api.openai.com/v1"; model = "gpt-4o-mini" }
                else -> { baseUrl = ""; model = "" }
            }
            result = null
            saveDraft()
        }
        LabeledField(t("接口地址"), baseUrl, { baseUrl = it }, "https://…")
        Text(
            if (preset == "自定义") t("填服务商给你的 OpenAI 兼容接口地址。")
            else t("已按 $preset 预填，一般不用改。"),
            style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
        )
        LabeledField(t("密钥"), apiKey, { apiKey = it }, t("粘贴你的密钥"), password = !showKey)
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { showKey = !showKey }) {
                Text(if (showKey) t("隐藏密钥") else t("显示密钥"))
            }
            Spacer(Modifier.weight(1f))
            TextButton(onClick = { saveDraft(); showGuide = true }) {
                Text(t("没有密钥？看申请教程"))
            }
        }
        LabeledField(t("模型名"), model, { model = it }, t("模型名"))
        SwitchRow(
            t("深度思考"),
            t("默认关。打开后 TA 回复前会想得更久，适合复杂剧情；日常聊天关着更快。"),
            thinking,
        ) { thinking = it; saveDraft() }
    }
    result?.let {
        Spacer(Modifier.height(6.dp))
        Text(t(it), style = MaterialTheme.typography.bodyMedium, color = Palette.Accent)
    }
    Spacer(Modifier.height(16.dp))
    Button(
        onClick = {
            if (busy) return@Button
            // 推荐路线地址/模型恒为自动填的值，不受高级区改动影响。
            val useBase = if (advanced) baseUrl.trim() else DEFAULT_BASE_URL
            val useModel = if (advanced) model.trim() else DEFAULT_MODEL_NAME
            val useName = if (advanced) preset else RECOMMENDED_PROVIDER_NAME
            val useThinking = advanced && thinking
            when {
                useBase.isBlank() || useModel.isBlank() ->
                    showMessage(t("接口地址和模型名都填一下。"))
                apiKey.isBlank() && savedProfileId == 0L ->
                    showMessage(t("密钥还没填。没有密钥也可以先跳过，回来再粘贴。"))
                else -> {
                    busy = true
                    result = t("正在测连接…")
                    saveDraft()
                    scope.launch {
                        // 先以非主用保存再测连接（0.1.17）：测不通不留坏主用，
                        // 测通了才设为主用。is_primary=false 要显式传，
                        // 免得后端「第一套自动主用」的兜底把没测通的扶正。
                        runCatching {
                            val fields = JSONObject()
                                .put("name", useName)
                                .put("base_url", useBase)
                                .put("model", useModel)
                                .put("thinking_mode", if (useThinking) "high" else "off")
                                .put("is_primary", false)
                                .put("is_fallback", false)
                            if (apiKey.isNotBlank()) fields.put("api_key", apiKey.trim())
                            val profile = if (savedProfileId == 0L) {
                                Api.createModelProfile(fields)
                                    ?: Api.modelProfiles().maxByOrNull { it.id }
                            } else {
                                Api.updateModelProfile(savedProfileId, fields)
                                    ?: Api.modelProfiles()
                                        .firstOrNull { it.id == savedProfileId }
                            }
                            val id = profile?.id ?: error(t("配置没保存上，再试一次。"))
                            savedProfileId = id
                            saveDraft()
                            val test = Api.testModelProfile(id)
                            if (test.ok) {
                                // 测通才扶正主用；扶正失败如实报错停在这步。
                                Api.updateModelProfile(
                                    id, JSONObject().put("is_primary", true),
                                )
                            }
                            test
                        }.onSuccess { test ->
                            result = if (test.ok) test.message
                            else test.message +
                                t("还没设为主用，改好再点一次测试连接；") +
                                t("也可以先跳过，用到时再补，已填的都留着。")
                            if (test.ok) onReady()
                        }.onFailure {
                            result = friendlyError(it, t("没连上，检查密钥和网络后再试。"))
                        }
                        busy = false
                    }
                }
            }
        },
        enabled = !busy,
        modifier = Modifier.fillMaxWidth().height(52.dp),
        colors = ButtonDefaults.buttonColors(containerColor = Palette.Accent),
        shape = RoundedCornerShape(14.dp),
    ) { Text(if (busy) t("正在测连接…") else t("测试连接")) }
    Spacer(Modifier.height(10.dp))
    OutlinedButton(
        onClick = { saveDraft(); onSkip() },
        enabled = !busy,
        modifier = Modifier.fillMaxWidth().height(48.dp),
        shape = RoundedCornerShape(14.dp),
    ) { Text(t("先跳过，先逛逛再回来填")) }
    Spacer(Modifier.height(6.dp))
    TextButton(
        onClick = {
            advanced = !advanced
            if (!advanced) {
                preset = RECOMMENDED_PROVIDER_NAME
                baseUrl = DEFAULT_BASE_URL
                model = DEFAULT_MODEL_NAME
                thinking = false
            }
            result = null
            saveDraft()
        },
        enabled = !busy,
        modifier = Modifier.fillMaxWidth(),
    ) { Text(if (advanced) t("回到推荐路线") else t("用其他模型（高级配置）")) }
}

@Composable
private fun OnboardingCreate(
    onCreate: () -> Unit,
    onImportCard: () -> Unit,
    onImportPackage: () -> Unit,
    onSkip: () -> Unit,
) {
    Text(t("把第一个 TA 接回家"), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
    Spacer(Modifier.height(8.dp))
    Text(
        t("三种方式选一种就行。之后随时能再添加，TA 的设定也能慢慢改。"),
        style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
    )
    Spacer(Modifier.height(16.dp))
    listOf(
        Triple(t("捏一个角色"), t("从名字、性格和你们的关系开始，一步步把 TA 捏出来。没有现成角色时，从这里开始最顺。"), onCreate),
        Triple(t("导入酒馆卡"), t("已经有 SillyTavern 角色卡？导入后 TA 的设定和世界书会一起带进来，开场白放进小剧场。"), onImportCard),
        Triple(t("导入角色包"), t("导入《朝守暮候》角色包（.zip），完整带入 TA 的设定。导入会新建一位 TA，不会覆盖已经在养的 TA。"), onImportPackage),
    ).forEach { (title, hint, action) ->
        PaperCard(onClick = action) {
            Text(t(title), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(4.dp))
            Text(t(hint), style = MaterialTheme.typography.bodyMedium, color = Palette.Muted)
        }
        Spacer(Modifier.height(10.dp))
    }
    Spacer(Modifier.height(6.dp))
    OutlinedButton(
        onClick = onSkip,
        modifier = Modifier.fillMaxWidth().height(48.dp),
        shape = RoundedCornerShape(14.dp),
    ) { Text(t("先逛逛，稍后再建")) }
}

@Composable
private fun OnboardingDone(modelReady: Boolean, onFinish: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        ChaoshouLogo(80.dp)
        Spacer(Modifier.height(18.dp))
        Text(t("都准备好了"), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(8.dp))
        Text(
            t("剩下的，交给慢慢相处。"),
            style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
        )
    }
    Spacer(Modifier.height(20.dp))
    PaperCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(26.dp).clip(CircleShape).background(Palette.AccentSoft),
                contentAlignment = Alignment.Center,
            ) { Text("✓", color = Palette.Accent, fontWeight = FontWeight.Bold) }
            Spacer(Modifier.width(10.dp))
            Column {
                Text(t("大模型"), fontWeight = FontWeight.SemiBold)
                Text(
                    if (modelReady) t("已添加，可以开始聊天。")
                    else t("还没添加。先逛逛没问题，真要聊天时再提醒你补上，已导入的都在。"),
                    style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                )
            }
        }
    }
    Spacer(Modifier.height(16.dp))
    Button(
        onClick = onFinish,
        modifier = Modifier.fillMaxWidth().height(52.dp),
        colors = ButtonDefaults.buttonColors(containerColor = Palette.Accent),
        shape = RoundedCornerShape(14.dp),
    ) { Text(t("开始相处")) }
}
