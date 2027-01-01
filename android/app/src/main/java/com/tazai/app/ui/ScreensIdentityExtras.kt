package com.tazai.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.tazai.app.data.GENDERS
import com.tazai.app.data.USER_GENDERS
import com.tazai.app.data.userGenderLabel
import com.tazai.app.data.userGenderValue

/**
 * 身份三件套（0.1.18）：性别（女/男/其他/不填）+ 代词 + 一句话设定。
 * 主身份（聊天偏好用户信息）与每个剧场身份（身份管理）共用同一组
 * 控件，落库字段分别走 settings user_gender/user_pronoun/user_intro
 * 与 theater_personas gender/pronoun/description。
 * gender 传落库值（""=不填），回调也回落库值。
 */
@Composable
fun IdentityFields(
    gender: String,
    onGenderChange: (String) -> Unit,
    pronoun: String,
    onPronounChange: (String) -> Unit,
    intro: String,
    onIntroChange: (String) -> Unit,
    introLabel: String = t("一句话设定（选填）"),
    introHint: String = t("比如：夜里睡不着的人，喜欢被惦记"),
) {
    Column {
        Spacer(Modifier.height(6.dp))
        Text(t("性别"), style = MaterialTheme.typography.labelMedium, color = Palette.Muted)
        Spacer(Modifier.height(6.dp))
        ChoiceChips(USER_GENDERS, userGenderLabel(gender)) { label ->
            onGenderChange(userGenderValue(label))
        }
        LabeledField(
            t("代词（选填）"), pronoun, { onPronounChange(it.take(12)) },
            t("比如：她 / 他 / TA，不填按性别自动"),
        )
        LabeledField(
            introLabel, intro, { onIntroChange(it.take(200)) }, introHint,
            singleLine = false, minLines = 2,
        )
    }
}

/**
 * 角色性别强制确认（0.1.18）：建角色/导入/入住判不出性别时弹，
 * 必须选女/男/其他之一才能继续；取消则停在原页，不默认女。
 */
@Composable
fun GenderConfirmDialog(
    characterName: String,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    ThemedDialog(
        title = t("确认性别"),
        onDismiss = onDismiss,
        content = {
            Column {
                Text(
                    t("没能从设定里判出「${characterName.ifBlank { t("这位 TA") }}」的性别。") +
                        t("选一个再继续，之后在角色资料里还能改；不选不会按「女」处理。"),
                    style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
                )
                Spacer(Modifier.height(12.dp))
                ChoiceChips(GENDERS, "") { onSelect(it) }
            }
        },
        buttons = {
            DialogButtons(
                confirmLabel = t("先不选"),
                dismissLabel = t("返回"),
                onDismiss = onDismiss,
                onConfirm = onDismiss,
            )
        },
    )
}
