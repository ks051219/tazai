package com.tazai.app.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.util.Locale

/**
 * 语音转文字发送（0.5.0 功能批④）：按住麦克风说话，系统语音识别
 * 转成文字进输入框，用户确认后再点发送。应用不保存、不上传录音，
 * TA 收到的只是文字；识别由手机系统服务完成，优先离线识别。
 * 录音权限正规申请：先说明用途再弹系统框，被拒明示原因并给
 * 直达系统设置入口；手机没有识别服务时明示降级用键盘语音输入。
 *
 * 0.5.1：真机识别转化太慢，入口暂时隐藏（代码与单测保留）。
 * 恢复时把 VOICE_INPUT_ENTRY_VISIBLE 改回 true 即可，聊天页与
 * 录音权限申请都只认这一个开关。
 */
const val VOICE_INPUT_ENTRY_VISIBLE = false

/** 识别文字拼进输入框：已有内容时补一个空格，不覆盖用户打的字。 */
fun mergeVoiceText(input: String, spoken: String): String {
    val clean = spoken.trim()
    if (clean.isEmpty()) return input
    if (input.isBlank()) return clean
    return if (input.endsWith(" ") || input.endsWith("\n")) input + clean else "$input $clean"
}

/** 识别错误码 → 人话（纯函数，单测锁文案类别）。 */
fun voiceErrorMessage(code: Int): String = when (code) {
    SpeechRecognizer.ERROR_NO_MATCH,
    SpeechRecognizer.ERROR_SPEECH_TIMEOUT,
    -> "没听清，再按住说一次试试。"
    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
        "没有录音权限，说不了话。可以去系统设置里打开麦克风权限。"
    SpeechRecognizer.ERROR_NETWORK,
    SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
    -> "系统识别连不上网。也可以用键盘上的语音输入打字。"
    SpeechRecognizer.ERROR_RECOGNIZER_BUSY ->
        "系统识别正忙，等一下再按住说。"
    SpeechRecognizer.ERROR_AUDIO ->
        "麦克风没收到声音，检查一下再试。"
    else -> "这次没识别出来，再按住说一次试试。"
}

private fun hasMicPermission(context: Context): Boolean =
    ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
        PackageManager.PERMISSION_GRANTED

private fun openAppSettings(context: Context) {
    runCatching {
        context.startActivity(
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", context.packageName, null),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }
}

/**
 * 按住说话按钮。onSpoken 收到最终识别文字（调用方拼进输入框）；
 * showMessage 展示人话提示。只加一个克制的麦克风入口，不改聊天页布局。
 */
@Composable
fun VoiceInputButton(
    onSpoken: (String) -> Unit,
    showMessage: (String) -> Unit,
) {
    val context = LocalContext.current
    var listening by remember { mutableStateOf(false) }
    var partial by remember { mutableStateOf("") }
    var explain by remember { mutableStateOf(false) }
    var denied by remember { mutableStateOf(false) }
    var unavailable by remember { mutableStateOf(false) }
    var recognizer by remember { mutableStateOf<SpeechRecognizer?>(null) }

    fun stopRecognizer() {
        runCatching { recognizer?.stopListening() }
    }

    fun startRecognizer() {
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            unavailable = true
            return
        }
        val rec = recognizer ?: SpeechRecognizer.createSpeechRecognizer(context).also { created ->
            created.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onError(error: Int) {
                    listening = false
                    partial = ""
                    // 用户松手太快触发的取消不算错误，不打扰。
                    if (error != SpeechRecognizer.ERROR_CLIENT) {
                        showMessage(t(voiceErrorMessage(error)))
                    }
                }
                override fun onResults(results: Bundle?) {
                    listening = false
                    val text = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull().orEmpty()
                    partial = ""
                    if (text.isNotBlank()) onSpoken(text)
                    else showMessage(t("没听清，再按住说一次试试。"))
                }
                override fun onPartialResults(partialResults: Bundle?) {
                    partial = partialResults
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull().orEmpty()
                }
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
            recognizer = created
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
            )
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            // 优先离线识别：能本机识别就不走网络（系统服务决定是否支持）。
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        }
        partial = ""
        listening = true
        runCatching { rec.startListening(intent) }.onFailure {
            listening = false
            unavailable = true
        }
    }

    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            showMessage(t("麦克风开好了，按住麦克风说话，松手转成文字。"))
        } else {
            denied = true
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            runCatching { recognizer?.destroy() }
            recognizer = null
        }
    }

    Text(
        if (listening) "🎙" else "🎤",
        style = MaterialTheme.typography.titleLarge,
        color = if (listening) Palette.Accent else Palette.Muted,
        modifier = Modifier
            .semantics { contentDescription = t("按住说话转文字") }
            .pointerInput(Unit) {
                detectTapGestures(
                    onPress = {
                        when {
                            !hasMicPermission(context) -> explain = true
                            !SpeechRecognizer.isRecognitionAvailable(context) ->
                                unavailable = true
                            else -> {
                                startRecognizer()
                                tryAwaitRelease()
                                stopRecognizer()
                            }
                        }
                    },
                )
            }
            .padding(6.dp),
    )

    if (listening) {
        // 非模态浮层：不抢触摸，松手事件仍回到按钮上结束识别。
        Popup(
            alignment = Alignment.BottomCenter,
            offset = IntOffset(0, -260),
            properties = PopupProperties(focusable = false),
        ) {
            Box(
                Modifier.clip(RoundedCornerShape(20.dp))
                    .background(Palette.Card)
                    .padding(horizontal = 24.dp, vertical = 20.dp),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("🎙", style = MaterialTheme.typography.headlineMedium)
                    Text(
                        t("正在听…松手就转成文字"),
                        style = MaterialTheme.typography.bodyMedium, color = Palette.Ink,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                    if (partial.isNotBlank()) {
                        Text(
                            partial,
                            style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
                            modifier = Modifier.padding(top = 6.dp),
                        )
                    }
                }
            }
        }
    }

    if (explain) {
        ThemedDialog(
            title = t("按住说话转文字"),
            onDismiss = { explain = false },
            content = {
                Text(
                    t("按住麦克风说话，手机系统会把声音转成文字放进输入框，你确认后再点发送。") +
                        t("应用不保存录音，TA 收到的只是文字。") +
                        t("这需要录音权限，只在你按住说话时用。"),
                    style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
                )
            },
            buttons = {
                DialogButtons(
                    confirmLabel = t("去开启"),
                    dismissLabel = t("以后再说"),
                    onDismiss = { explain = false },
                    onConfirm = {
                        explain = false
                        val activity = context as? Activity
                        val askedBefore = activity != null &&
                            !ActivityCompat.shouldShowRequestPermissionRationale(
                                activity, Manifest.permission.RECORD_AUDIO,
                            )
                        // 系统不再弹框时直接去设置，不让按钮点了没反应。
                        if (askedBefore && denied) openAppSettings(context)
                        else launcher.launch(Manifest.permission.RECORD_AUDIO)
                    },
                )
            },
        )
    }

    if (denied) {
        ThemedDialog(
            title = t("麦克风没开"),
            onDismiss = { denied = false },
            content = {
                Text(
                    t("刚才没有允许录音：按住说话用不了，打字不受影响。") +
                        t("想用的话去系统设置里打开麦克风权限，") +
                        t("或者用键盘上的语音输入。"),
                    style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
                )
            },
            buttons = {
                DialogButtons(
                    confirmLabel = t("去系统设置"),
                    dismissLabel = t("知道了"),
                    onDismiss = { denied = false },
                    onConfirm = {
                        denied = false
                        openAppSettings(context)
                    },
                )
            },
        )
    }

    if (unavailable) {
        ThemedDialog(
            title = t("这台手机没有语音识别服务"),
            onDismiss = { unavailable = false },
            content = {
                Text(
                    t("系统里找不到能把说话转成文字的服务，按住说话暂时用不了。") +
                        t("可以用键盘上的语音输入打字，效果一样，TA 收到的都是文字。"),
                    style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
                )
            },
            buttons = {
                DialogButtons(
                    confirmLabel = t("知道了"),
                    dismissLabel = t("关闭"),
                    onDismiss = { unavailable = false },
                    onConfirm = { unavailable = false },
                )
            },
        )
    }
}
