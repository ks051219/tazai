package com.tazai.app.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp

/**
 * 隐私政策（0.3.0）：内嵌离线页面，不联网，文本与官网隐私政策页一致，
 * 生效日期 2027-01-01。中英跟随界面语言：中文界面看中文，
 * 英文（及语言包）界面看英文——EnStrings 暂无此长文本词条，
 * 故在此按当前语言直接选文本，不走 t() 逐句翻译。
 */
fun privacyPolicyEnglish(): Boolean = LangStore.code.value != "zh"

private const val PRIVACY_EMAIL = "siben8@gmail.com"
private const val PRIVACY_EFFECTIVE_DATE = "2027-01-02"

/** 一节政策：小标题 + 正文，拼起来即官网原文。 */
private data class PrivacySection(val heading: String, val body: String)

private class PrivacyText(
    val title: String,
    val effectiveLabel: String,
    val intro: String,
    val sections: List<PrivacySection>,
    val closing: String,
    val contactPrefix: String,
    val contactSuffix: String,
    val copyLabel: String,
    val copiedMessage: String,
)

private val PRIVACY_ZH = PrivacyText(
    title = "隐私政策",
    effectiveLabel = "生效日期：$PRIVACY_EFFECTIVE_DATE",
    intro = "朝守暮候是一款单用户、多角色的 AI 养成陪伴安卓应用。" +
        "我们的原则很简单：你的数据只属于你，只留在你的手机上。",
    sections = listOf(
        PrivacySection(
            "1. 数据只存手机。",
            "角色、聊天记录、记忆、日记、世界书等全部数据只保存在你的手机本地。" +
                "我们没有服务器，不提供账号注册，也无法查看你的任何内容。",
        ),
        PrivacySection(
            "2. 密钥只存本机。",
            "你填写的模型服务商密钥与语音服务商密钥只保存在手机本地，不会上传，也不会包含在备份文件中。",
        ),
        PrivacySection(
            "3. 出网只有四处。",
            "一是模型接口：为了生成回复，应用会把对话内容发送给你自己填写的模型服务商（例如 DeepSeek），相关费用由你与该服务商结算，对话内容在服务商一侧如何处理，适用该服务商的隐私政策，请在使用前自行了解。二是语音合成：配了语音服务商后，TA 主动消息里自动带语音的那句话会发送给你自己填写的语音服务商（例如火山豆包、Fish Audio、MiniMax）合成声音，费用由你与该服务商结算，适用该服务商的隐私政策；没配语音或选「只文字」时不会发送。三是天气：填了城市后，应用会向天气服务查询天气（Open-Meteo 主源，主源限流或异常时自动切换挪威气象局 MET Norway 备源），只发送城市名及由城市名查得的坐标（截断到小数点后 4 位），不发送你的实时位置。天气数据来源：Open-Meteo 与 MET Norway（CC BY 4.0）。四是检查更新：应用会访问 GitHub 获取版本信息。另外，按住说话转文字入口目前暂时隐藏，应用不会申请录音权限、也不会调用系统语音识别；恢复后由手机系统语音识别服务完成，应用不保存录音、只把识别出的文字放进输入框，系统服务是否联网识别由手机系统决定。除此之外，应用不向我们的服务器发送任何数据——我们没有服务器。",
        ),
        PrivacySection(
            "4. 不收集、不上传、不出售个人数据。",
            "应用不含广告与统计分析 SDK，不收集设备标识、位置或使用行为数据。",
        ),
        PrivacySection(
            "5. 备份由你保管。",
            "备份文件由你自己导出和保存，请妥善保管。卸载应用后，手机本地的应用数据随之删除。",
        ),
    ),
    closing = "如本政策有更新，会在官网隐私政策页面公布并更新生效日期。",
    contactPrefix = "疑问可发送邮件至 ",
    contactSuffix = " 与我们联系。",
    copyLabel = "复制邮箱",
    copiedMessage = "邮箱已复制",
)

private val PRIVACY_EN = PrivacyText(
    title = "Privacy Policy",
    effectiveLabel = "Effective date: $PRIVACY_EFFECTIVE_DATE",
    intro = "Zhaoshou Muhou is a single-user, multi-character AI companionship " +
        "and raising app for Android. Our principle is simple: your data belongs " +
        "to you, and stays on your phone.",
    sections = listOf(
        PrivacySection(
            "1. Data stays on your phone.",
            "Characters, chat history, memories, diaries, world books, and all " +
                "other data are stored only locally on your device. We operate no " +
                "servers, offer no accounts, and cannot access any of your content.",
        ),
        PrivacySection(
            "2. Keys stay on your device.",
            "The API keys you enter for your model provider and your voice (TTS) provider are stored only locally. " +
                "They are never uploaded and are excluded from backup files.",
        ),
        PrivacySection(
            "3. Network traffic goes to four places only.",
            "First, the model provider: to generate replies, the app sends conversation content to the model provider you configure yourself (for example, DeepSeek). Fees are settled between you and that provider, and how the provider handles conversation content is governed by that provider's own privacy policy, which you should review before use. Second, voice synthesis: if you configure a voice provider, a proactive message that automatically carries voice is sent to the voice provider you configure yourself (for example, Volcano Doubao, Fish Audio, or MiniMax) to synthesize speech. Fees are settled between you and that provider, under that provider's own privacy policy; nothing is sent if voice is not configured or set to text only. Third, weather: if you enter a city, the app queries a weather service (Open-Meteo as the primary source, automatically switching to MET Norway, the Norwegian Meteorological Institute, as backup when the primary is rate-limited or down), sending only the city name and the coordinates looked up from that city name (truncated to 4 decimal places), never your real-time location. Weather data sources: Open-Meteo and MET Norway (CC BY 4.0). Fourth, update checks: the app contacts GitHub to check for new versions. Separately, the hold-to-talk dictation entry is currently hidden: the app does not request microphone permission or call system speech recognition. When it returns, dictation is performed by your phone's system speech recognition service: the app does not store recordings and only puts the recognized text into the input box; whether the system service uses the network is decided by your phone system. Beyond these, the app sends no data to our servers — we operate none.",
        ),
        PrivacySection(
            "4. We do not collect, upload, or sell personal data.",
            "The app contains no advertising or analytics SDKs and collects no " +
                "device identifiers, location, or usage data.",
        ),
        PrivacySection(
            "5. Backups are yours to keep.",
            "Backup files are exported and stored by you; please keep them safe. " +
                "Uninstalling the app deletes its local data from your phone.",
        ),
    ),
    closing = "If this policy changes, the updated version will be published on the official privacy policy page with a new effective date.",
    contactPrefix = "Questions can be sent to ",
    contactSuffix = ".",
    copyLabel = "Copy email",
    copiedMessage = "Email copied",
)

@Composable
fun PrivacyPolicyScreen(
    onBack: () -> Unit,
    showMessage: (String) -> Unit,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val text = if (privacyPolicyEnglish()) PRIVACY_EN else PRIVACY_ZH

    fun copyEmail() {
        clipboard.setText(AnnotatedString(PRIVACY_EMAIL))
        showMessage(text.copiedMessage)
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            ScreenHeader(text.title, text.effectiveLabel, onBack)
        }
        item {
            PaperCard {
                SelectionContainer {
                    Column {
                        Text(
                            text.intro,
                            style = MaterialTheme.typography.bodyMedium,
                            color = Palette.Ink,
                        )
                        text.sections.forEach { section ->
                            Spacer(Modifier.height(16.dp))
                            Text(
                                section.heading,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = Palette.Ink,
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                section.body,
                                style = MaterialTheme.typography.bodyMedium,
                                color = Palette.Ink,
                            )
                        }
                        Spacer(Modifier.height(16.dp))
                        Text(
                            text.closing,
                            style = MaterialTheme.typography.bodyMedium,
                            color = Palette.Ink,
                        )
                    }
                }
                Spacer(Modifier.height(16.dp))
                // 联系邮箱：点这句走 mailto（没装邮件应用则退回复制），
                // 下面另给「复制邮箱」，两种都能用。整句一个 Text，
                // 英文长句自然换行，不挤邮箱。
                Text(
                    buildAnnotatedString {
                        append(text.contactPrefix)
                        withStyle(
                            SpanStyle(
                                color = Palette.Accent,
                                textDecoration = TextDecoration.Underline,
                            )
                        ) { append(PRIVACY_EMAIL) }
                        append(text.contactSuffix)
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = Palette.Ink,
                    modifier = Modifier.clickable {
                        val intent = Intent(
                            Intent.ACTION_SENDTO,
                            Uri.parse("mailto:$PRIVACY_EMAIL"),
                        )
                        runCatching { context.startActivity(intent) }
                            .onFailure { copyEmail() }
                    },
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    text.copyLabel,
                    style = MaterialTheme.typography.bodyMedium,
                    color = Palette.Accent,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.clickable { copyEmail() }
                        .padding(vertical = 6.dp),
                )
            }
        }
        item { Spacer(Modifier.height(16.dp)) }
    }
}
