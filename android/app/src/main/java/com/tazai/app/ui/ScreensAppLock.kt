package com.tazai.app.ui

import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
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
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import com.tazai.app.core.AppLock

/** 指纹可用状态，给人话。 */
private enum class FingerprintState { Available, NoHardware, NotEnrolled, Unavailable }

private fun fingerprintState(context: android.content.Context): FingerprintState =
    when (
        BiometricManager.from(context)
            .canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_WEAK)
    ) {
        BiometricManager.BIOMETRIC_SUCCESS -> FingerprintState.Available
        BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE -> FingerprintState.NoHardware
        BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED -> FingerprintState.NotEnrolled
        else -> FingerprintState.Unavailable
    }

/** 弹系统指纹框。成功回调 onSuccess；取消/失败回调 onError(人话提示)，PIN 始终可兜底。 */
private fun promptFingerprint(
    activity: FragmentActivity,
    onSuccess: () -> Unit,
    onError: (String) -> Unit,
) {
    val prompt = BiometricPrompt(
        activity,
        ContextCompat.getMainExecutor(activity),
        object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                onSuccess()
            }

            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                // 用户主动取消/点「用密码」不算错误，静默回到 PIN 输入。
                if (errorCode == BiometricPrompt.ERROR_USER_CANCELED ||
                    errorCode == BiometricPrompt.ERROR_NEGATIVE_BUTTON ||
                    errorCode == BiometricPrompt.ERROR_CANCELED
                ) return
                onError(t("指纹没能用上（$errString），用密码解锁吧。"))
            }

            override fun onAuthenticationFailed() {
                onError(t("指纹没认出来，再试一次，或者用密码。"))
            }
        },
    )
    prompt.authenticate(
        BiometricPrompt.PromptInfo.Builder()
            .setTitle(t("解锁《朝守暮候》"))
            .setSubtitle(t("用指纹确认是你"))
            .setNegativeButtonText(t("用密码"))
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_WEAK)
            .build()
    )
}

/**
 * 锁屏：已设 PIN 时启动先到这里。指纹可用且开启则自动弹框，PIN 输入始终兜底，
 * 不会把用户锁死在外面（除非 PIN 和指纹都丢了——那是应用锁的本意）。
 */
@Composable
fun LockScreen(onUnlocked: () -> Unit) {
    val context = LocalContext.current
    var pin by remember { mutableStateOf("") }
    var hint by remember { mutableStateOf<String?>(null) }
    val fingerprint = remember { fingerprintState(context) }
    val useFingerprint = AppLock.isBiometricEnabled(context) &&
        fingerprint == FingerprintState.Available

    fun tryFingerprint() {
        val activity = context as? FragmentActivity
        if (activity == null) {
            hint = t("指纹框没能打开，用密码解锁吧。")
            return
        }
        runCatching {
            promptFingerprint(
                activity,
                onSuccess = onUnlocked,
                onError = { hint = it },
            )
        }.onFailure { hint = t("指纹框没能打开，用密码解锁吧。") }
    }

    LaunchedEffect(Unit) {
        if (useFingerprint) tryFingerprint()
    }

    Column(
        Modifier.fillMaxSize().padding(horizontal = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(Modifier.height(140.dp))
        Text(t("朝守暮候"), style = MaterialTheme.typography.headlineMedium)
        Spacer(Modifier.height(12.dp))
        Text(
            when {
                useFingerprint -> t("用指纹，或者输入密码")
                fingerprint == FingerprintState.NoHardware ->
                    t("这台手机没有指纹硬件，输入密码解锁")
                else -> t("输入密码解锁")
            },
            style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
        )
        Spacer(Modifier.height(24.dp))
        LabeledField(
            t("密码（4–6 位数字）"), pin,
            { pin = it.filter { ch -> ch.isDigit() }.take(6) },
            t("输入密码"),
            keyboardType = KeyboardType.NumberPassword,
            password = true,
        )
        hint?.let {
            Spacer(Modifier.height(8.dp))
            Text(t(it), style = MaterialTheme.typography.bodyMedium, color = Palette.Danger)
        }
        Spacer(Modifier.height(16.dp))
        Button(
            onClick = {
                if (AppLock.verifyPin(context, pin)) {
                    onUnlocked()
                } else {
                    hint = t("密码不对，再想想。")
                    pin = ""
                }
            },
            enabled = AppLock.isValidPin(pin),
            modifier = Modifier.fillMaxWidth().height(52.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Palette.Accent),
        ) { Text(t("解锁")) }
        if (useFingerprint) {
            Spacer(Modifier.height(10.dp))
            TextButton(onClick = { tryFingerprint() }) {
                Text(t("用指纹解锁"), color = Palette.Accent)
            }
        }
    }
}

/** 应用锁设置：设置/修改/关闭 PIN + 指纹开关。修改与关闭都要先验旧 PIN。 */
@Composable
fun AppLockSettingsScreen(
    onBack: () -> Unit,
    showMessage: (String) -> Unit,
) {
    val context = LocalContext.current
    var hasPin by remember { mutableStateOf(AppLock.hasPin(context)) }
    var biometricOn by remember { mutableStateOf(AppLock.isBiometricEnabled(context)) }
    var autoLockMinutes by remember { mutableStateOf(AppLock.autoLockMinutes(context)) }
    val fingerprint = remember { fingerprintState(context) }

    var oldPin by remember { mutableStateOf("") }
    var newPin by remember { mutableStateOf("") }
    var confirmPin by remember { mutableStateOf("") }
    var confirmClose by remember { mutableStateOf(false) }

    fun digitsOnly(value: String) = value.filter { it.isDigit() }.take(6)

    fun savePin() {
        if (hasPin && !AppLock.verifyPin(context, oldPin)) {
            showMessage(t("现在的密码不对。"))
            return
        }
        if (!AppLock.isValidPin(newPin)) {
            showMessage(t("新密码要 4–6 位数字。"))
            return
        }
        if (newPin != confirmPin) {
            showMessage(t("两次输入的新密码不一样。"))
            return
        }
        AppLock.setPin(context, newPin)
        hasPin = true
        oldPin = ""; newPin = ""; confirmPin = ""
        showMessage(t("应用锁密码设好了，下次打开先确认是你。"))
    }

    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 20.dp)) {
        item {
            ScreenHeader(t("应用锁"), t("打开应用先确认是你，密码只存摘要不存明文"), onBack)
            PaperCard {
                Text(
                    if (hasPin) t("已开启：每次打开《朝守暮候》都要先解锁。") else t("还没开启。设一个 4–6 位数字密码，打开应用时先确认是你。"),
                    style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
                )
                if (hasPin) {
                    LabeledField(
                        t("现在的密码"), oldPin, { oldPin = digitsOnly(it) }, t("先验一下旧密码"),
                        keyboardType = KeyboardType.NumberPassword, password = true,
                    )
                }
                LabeledField(
                    if (hasPin) t("新密码") else t("密码"), newPin, { newPin = digitsOnly(it) },
                    t("4–6 位数字"),
                    keyboardType = KeyboardType.NumberPassword, password = true,
                )
                LabeledField(
                    t("再输一次"), confirmPin, { confirmPin = digitsOnly(it) }, t("确认新密码"),
                    keyboardType = KeyboardType.NumberPassword, password = true,
                )
                Spacer(Modifier.height(12.dp))
                Button(
                    onClick = { savePin() },
                    modifier = Modifier.fillMaxWidth().height(50.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Palette.Accent),
                ) { Text(if (hasPin) t("修改密码") else t("开启应用锁")) }
            }

            Spacer(Modifier.height(14.dp))
            PaperCard {
                SwitchRow(
                    title = t("指纹解锁"),
                    hint = when {
                        fingerprint == FingerprintState.NoHardware ->
                            t("这台手机没有指纹硬件，只能用密码。")
                        fingerprint == FingerprintState.NotEnrolled ->
                            t("还没在系统里录入指纹，先去系统设置里录入。")
                        fingerprint != FingerprintState.Available ->
                            t("指纹暂时不可用，先用密码。")
                        !hasPin -> t("先设置密码，才能打开指纹解锁（指纹只是捷径，密码是兜底）。")
                        else -> t("打开应用时自动弹指纹框，密码随时可兜底。")
                    },
                    checked = biometricOn && hasPin,
                    enabled = hasPin && fingerprint == FingerprintState.Available,
                ) { enabled ->
                    AppLock.setBiometricEnabled(context, enabled)
                    biometricOn = enabled
                    showMessage(if (enabled) t("指纹解锁打开了。") else t("指纹解锁关掉了，只用密码。"))
                }
            }

            Spacer(Modifier.height(14.dp))
            SettingsSectionCard(
                t("自动锁定"), t("离开应用后多久锁定，回来要重新解锁"),
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(0 to "立即", 1 to "1 分钟", 5 to "5 分钟").forEach { (mins, label) ->
                        if (autoLockMinutes == mins) {
                            Button(
                                onClick = {},
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = Palette.Accent),
                            ) { Text(t(label)) }
                        } else {
                            OutlinedButton(onClick = {
                                autoLockMinutes = mins
                                AppLock.setAutoLockMinutes(context, mins)
                                showMessage("自动锁定设为$label。")
                            }) { Text(t(label)) }
                        }
                    }
                }
            }

            if (hasPin) {
                Spacer(Modifier.height(14.dp))
                PaperCard {
                    Text(t("关闭应用锁"), style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        t("关闭要先在上面输入现在的密码。关闭后打开应用不再确认身份，指纹开关也会一起关掉。"),
                        style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
                    )
                    Spacer(Modifier.height(12.dp))
                    OutlinedButton(
                        onClick = {
                            if (AppLock.verifyPin(context, oldPin)) {
                                confirmClose = true
                            } else {
                                showMessage(t("先在上面输入现在的密码，验对了才能关闭。"))
                            }
                        },
                        modifier = Modifier.fillMaxWidth().height(48.dp),
                    ) { Text(t("关闭应用锁"), color = Palette.Danger) }
                }
            }
            Spacer(Modifier.height(32.dp))
        }
    }

    if (confirmClose) {
        ConfirmDialog(
            title = t("关闭应用锁？"),
            text = t("之后打开《朝守暮候》就直接进主界面，不再确认身份。"),
            confirmLabel = t("关闭"),
            danger = true,
            onDismiss = { confirmClose = false },
            onConfirm = {
                AppLock.clearPin(context)
                hasPin = false
                biometricOn = false
                oldPin = ""; newPin = ""; confirmPin = ""
                confirmClose = false
                showMessage(t("应用锁关掉了。"))
            },
        )
    }
}
