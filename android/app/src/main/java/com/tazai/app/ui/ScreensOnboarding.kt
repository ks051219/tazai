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
import com.tazai.app.data.Api
import com.tazai.app.data.friendlyError
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * 首次安装引导（0.1.16，照已批准设计稿）：
 * 欢迎 → 添加大模型（预设/测连接，可跳过）→ 建第一个 TA 三选 → 完成。
 * 跳过模型后用到时在聊天页弹补配提醒（App.kt）。存量用户不进引导。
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
    var step by remember { mutableStateOf(0) }
    var modelReady by remember { mutableStateOf(false) }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 28.dp),
    ) {
        Text(
            "第 ${step + 1} 步，共 4 步",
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
            0 -> OnboardingWelcome { step = 1 }
            1 -> OnboardingModel(
                onReady = { modelReady = true; step = 2 },
                onSkip = { step = 2 },
                showMessage = showMessage,
            )
            2 -> OnboardingCreate(
                onCreate = onCreate,
                onImportCard = onImportCard,
                onImportPackage = onImportPackage,
                onSkip = { step = 3 },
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
        Text("朝守暮候", style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(6.dp))
        Text("守晨昏，候归来", style = MaterialTheme.typography.titleMedium, color = Palette.Accent)
        Spacer(Modifier.height(10.dp))
        Text(
            "TA 会记得你们，也会过自己的日子。不用一次设置完，慢慢来就好。",
            style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
        )
    }
    Spacer(Modifier.height(24.dp))
    listOf(
        "记得重要的事" to "小事会慢慢淡去，重要的事会一直留着，手账里都能看到。",
        "有自己的日常" to "TA 有自己的生活，也会按你设的频率主动来找你。",
        "关系慢慢长" to "性格、称呼和相处方式，都会随着相处一点点变化。",
    ).forEach { (title, hint) ->
        PaperCard {
            Text(title, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(4.dp))
            Text(hint, style = MaterialTheme.typography.bodyMedium, color = Palette.Muted)
        }
        Spacer(Modifier.height(10.dp))
    }
    Spacer(Modifier.height(8.dp))
    Button(
        onClick = onNext,
        modifier = Modifier.fillMaxWidth().height(52.dp),
        colors = ButtonDefaults.buttonColors(containerColor = Palette.Accent),
        shape = RoundedCornerShape(14.dp),
    ) { Text("开始") }
}

@Composable
private fun OnboardingModel(
    onReady: () -> Unit,
    onSkip: () -> Unit,
    showMessage: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var preset by remember { mutableStateOf("DeepSeek") }
    var baseUrl by remember { mutableStateOf("https://api.deepseek.com/v1") }
    var model by remember { mutableStateOf("deepseek-flash") }
    var apiKey by remember { mutableStateOf("") }
    var showKey by remember { mutableStateOf(false) }
    var thinking by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    var savedProfileId by remember { mutableStateOf(0L) }

    Text("先给 TA 接上大模型", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
    Spacer(Modifier.height(8.dp))
    Text(
        "TA 的回复由你自己的大模型服务生成。选一个服务商，填上密钥就能聊；也可以先跳过，用到时再补。",
        style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
    )
    Spacer(Modifier.height(16.dp))
    ChoiceChips(listOf("DeepSeek", "OpenAI", "自定义"), preset) { picked ->
        preset = picked
        when (picked) {
            "DeepSeek" -> { baseUrl = "https://api.deepseek.com/v1"; model = "deepseek-flash" }
            "OpenAI" -> { baseUrl = "https://api.openai.com/v1"; model = "gpt-4o-mini" }
            else -> { baseUrl = ""; model = "" }
        }
        result = null
    }
    LabeledField("接口地址", baseUrl, { baseUrl = it }, "https://…")
    Text(
        if (preset == "自定义") "填服务商给你的 OpenAI 兼容接口地址。"
        else "已按 $preset 预填，一般不用改。",
        style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
    )
    LabeledField("密钥 API Key", apiKey, { apiKey = it }, "粘贴你的密钥", password = !showKey)
    Row(verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = { showKey = !showKey }) {
            Text(if (showKey) "隐藏密钥" else "显示密钥")
        }
    }
    LabeledField("模型名", model, { model = it }, "模型名")
    SwitchRow(
        "深度思考",
        "默认关。打开后 TA 回复前会想得更久，适合复杂剧情；日常聊天关着更快。",
        thinking,
    ) { thinking = it }
    result?.let {
        Spacer(Modifier.height(6.dp))
        Text(it, style = MaterialTheme.typography.bodyMedium, color = Palette.Accent)
    }
    Spacer(Modifier.height(16.dp))
    Button(
        onClick = {
            if (busy) return@Button
            when {
                baseUrl.isBlank() || model.isBlank() ->
                    showMessage("接口地址和模型名都填一下。")
                apiKey.isBlank() && savedProfileId == 0L ->
                    showMessage("密钥还没填。没有密钥也可以先跳过这一步。")
                else -> {
                    busy = true
                    result = "正在测连接…"
                    scope.launch {
                        // 先以非主用保存再测连接（0.1.17）：测不通不留坏主用，
                        // 跳过后补配提醒还能再弹、去设置补好就能聊；
                        // 测通了才设为主用。is_primary=false 要显式传，
                        // 免得后端「第一套自动主用」的兜底把没测通的扶正。
                        runCatching {
                            val fields = JSONObject()
                                .put("name", preset)
                                .put("base_url", baseUrl.trim())
                                .put("model", model.trim())
                                .put("thinking_mode", if (thinking) "high" else "off")
                                .put("is_primary", false)
                                .put("is_fallback", false)
                            if (apiKey.isNotBlank()) fields.put("api_key", apiKey.trim())
                            val profile = if (savedProfileId == 0L) {
                                Api.createModelProfile(fields)
                                    ?: Api.modelProfiles().maxByOrNull { it.id }
                            } else {
                                Api.updateModelProfile(savedProfileId, fields)
                                    ?: Api.modelProfiles().firstOrNull { it.id == savedProfileId }
                            }
                            val id = profile?.id ?: error("配置没保存上，再试一次。")
                            savedProfileId = id
                            val test = Api.testModelProfile(id)
                            if (test.ok) {
                                // 测通才扶正主用；扶正失败如实报错停在这步，
                                // 不假装就绪（配置已保存，改好再点一次即可）。
                                Api.updateModelProfile(
                                    id, JSONObject().put("is_primary", true),
                                )
                            }
                            test
                        }.onSuccess { test ->
                            result = if (test.ok) {
                                test.message
                            } else {
                                // 如实显示后端测连接结果，并说明还没设为主用。
                                test.message +
                                    "还没设为主用，检查地址、模型名和密钥再试；" +
                                    "也可以先跳过，用到时再补。"
                            }
                            if (test.ok) onReady()
                        }.onFailure {
                            result = friendlyError(it, "连接没通，检查地址、模型名和密钥再试。")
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
    ) { Text(if (busy) "正在测连接…" else "测连接并继续") }
    Spacer(Modifier.height(10.dp))
    OutlinedButton(
        onClick = onSkip,
        enabled = !busy,
        modifier = Modifier.fillMaxWidth().height(48.dp),
        shape = RoundedCornerShape(14.dp),
    ) { Text("先跳过，用到时再补") }
    Spacer(Modifier.height(12.dp))
    Text(
        "密钥只保存在这台手机上，请求直接发往你填写的服务商，不经过《朝守暮候》的服务器。",
        style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
    )
}

@Composable
private fun OnboardingCreate(
    onCreate: () -> Unit,
    onImportCard: () -> Unit,
    onImportPackage: () -> Unit,
    onSkip: () -> Unit,
) {
    Text("把第一个 TA 接回家", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
    Spacer(Modifier.height(8.dp))
    Text(
        "三种方式选一种就行。之后随时能再添加，TA 的设定也能慢慢改。",
        style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
    )
    Spacer(Modifier.height(16.dp))
    listOf(
        Triple("捏一个角色", "从名字、性格和你们的关系开始，一步步把 TA 捏出来。没有现成角色时，从这里开始最顺。", onCreate),
        Triple("导入酒馆卡", "已经有 SillyTavern 角色卡？导入后 TA 的设定和世界书会一起带进来，开场白放进小剧场。", onImportCard),
        Triple("导入角色包", "导入《朝守暮候》角色包（.zip），完整带入 TA 的设定。导入会新建一位 TA，不会覆盖已经在养的 TA。", onImportPackage),
    ).forEach { (title, hint, action) ->
        PaperCard(onClick = action) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(4.dp))
            Text(hint, style = MaterialTheme.typography.bodyMedium, color = Palette.Muted)
        }
        Spacer(Modifier.height(10.dp))
    }
    Spacer(Modifier.height(6.dp))
    OutlinedButton(
        onClick = onSkip,
        modifier = Modifier.fillMaxWidth().height(48.dp),
        shape = RoundedCornerShape(14.dp),
    ) { Text("先逛逛，稍后再建") }
}

@Composable
private fun OnboardingDone(modelReady: Boolean, onFinish: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        ChaoshouLogo(80.dp)
        Spacer(Modifier.height(18.dp))
        Text("都准备好了", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(8.dp))
        Text(
            "剩下的，交给慢慢相处。",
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
                Text("大模型", fontWeight = FontWeight.SemiBold)
                Text(
                    if (modelReady) "已添加，可以开始聊天。"
                    else "还没添加，第一次聊天时会提醒你补上。",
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
    ) { Text("开始相处") }
}
