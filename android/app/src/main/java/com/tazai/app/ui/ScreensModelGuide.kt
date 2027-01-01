package com.tazai.app.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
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
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * 配模型人话说明与申请密钥教程（0.2.2）：
 * 引导第二步与模型设置页共用。三件事说清费用、数据在哪、
 * 聊天内容发给谁；教程以 DeepSeek 为例，手机照着点。
 */

/** 三件事：费用谁收 / 角色记忆在哪 / 聊天内容发给谁。 */
@Composable
fun ModelThreeThingsCard() {
    PaperCard {
        Text(t("先说清三件事"), style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(10.dp))
        ModelThreeThingsContent()
    }
}

/** 三件事正文（模型页折叠区复用，不带卡片外壳）。 */
@Composable
fun ModelThreeThingsContent() {
        ThreeThingRow(
            t("费用由模型服务商收"),
            t("《朝守暮候》本身不收费。TA 每回一句话，服务商按用量扣一点。") +
                t("日常聊天一个月通常几元到几十元，先充小额（比如 10 元）试试，") +
                t("用多少看服务商账单，不用就不再充。"),
        )
        ThreeThingRow(
            t("角色和记忆在你手机里"),
            t("TA 的设定、你们的聊天、记忆和手账都存在这台手机上，") +
                t("不上传到《朝守暮候》的服务器（我们也没有服务器收这些）。"),
        )
        ThreeThingRow(
            t("聊天内容会发给所选服务商"),
            t("TA 回话时，这次聊天的内容会发给你选的模型服务商生成回复，") +
                t("密钥也只保存在这台手机上、直接发往服务商。") +
                t("介意哪家，就换一家你信得过的。"),
        )
}

@Composable
private fun ThreeThingRow(title: String, body: String) {
    Row(Modifier.padding(vertical = 5.dp)) {
        Box(
            Modifier.size(8.dp).padding(top = 0.dp).clip(CircleShape)
                .background(Palette.Accent),
        )
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(t(title), fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(2.dp))
            Text(t(body), style = MaterialTheme.typography.bodyMedium, color = Palette.Muted)
        }
    }
}

/** 申请密钥图文教程（DeepSeek 为例）：分步照着点，可跳浏览器打开开放平台。 */
@Composable
fun ModelKeyGuideScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 16.dp),
    ) {
        ScreenHeader(t("怎么申请密钥"), t("以 DeepSeek 为例，手机上照着点，大约两分钟"), onBack)
        Text(
            t("密钥就是服务商给你的一串钥匙（sk- 开头），TA 靠它去服务商那边生成回复。") +
                t("申请免费，聊天时才按用量扣费。"),
            style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
        )
        Spacer(Modifier.height(16.dp))
        GuideStep(
            1, t("打开 DeepSeek 开放平台"),
            t("点下面按钮，用手机浏览器打开 platform.deepseek.com。") +
                t("注意认准这个地址，别进仿冒站。"),
        )
        GuideStep(
            2, t("注册并登录"),
            t("点页面上的「注册/登录」，用手机号或邮箱注册一个账号，再登录进来。"),
        )
        GuideStep(
            3, t("先充一点小额"),
            t("登录后找到「充值」或「费用」入口，先充 10 元左右就行。") +
                t("没余额时密钥测连接会提示余额不足；日常聊天一个月通常几元到几十元。"),
        )
        GuideStep(
            4, t("创建一把密钥"),
            t("找到「API Keys」入口，点「创建 API Key」，随便起个名字（比如「朝守暮候」），") +
                t("创建后会出现一串 sk- 开头的密钥。"),
        )
        GuideStep(
            5, t("复制密钥，回来粘贴"),
            t("点密钥旁边的复制（只显示这一次，错过就删掉重建一把）。") +
                t("回到《朝守暮候》，粘贴到密钥框里，点「测试连接」。") +
                t("接口地址和模型名已经自动填好了，不用你管。"),
        )
        GuideStep(
            6, t("密钥别发给别人"),
            t("密钥等于你的钱包钥匙，只粘贴进《朝守暮候》这台手机里，") +
                t("不要发给任何人，也不要截图发到网上。"),
        )
        Spacer(Modifier.height(8.dp))
        Button(
            onClick = {
                runCatching {
                    context.startActivity(
                        Intent(Intent.ACTION_VIEW, Uri.parse("https://platform.deepseek.com"))
                    )
                }
            },
            modifier = Modifier.fillMaxWidth().height(52.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Palette.Accent),
            shape = RoundedCornerShape(14.dp),
        ) { Text(t("打开 DeepSeek 开放平台")) }
        Spacer(Modifier.height(10.dp))
        OutlinedButton(
            onClick = onBack,
            modifier = Modifier.fillMaxWidth().height(48.dp),
            shape = RoundedCornerShape(14.dp),
        ) { Text(t("复制好了，回去粘贴")) }
        Spacer(Modifier.height(16.dp))
        Text(
            t("用其他服务商也一样：去那家的开放平台注册、充值、创建密钥，") +
                t("回来在「用其他模型」里填它给的接口地址、模型名和密钥。"),
            style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
        )
        Spacer(Modifier.height(32.dp))
    }
}

@Composable
private fun GuideStep(number: Int, title: String, body: String) {
    PaperCard {
        Row(verticalAlignment = Alignment.Top) {
            Box(
                Modifier.size(28.dp).clip(CircleShape).background(Palette.AccentSoft),
                contentAlignment = Alignment.Center,
            ) {
                Text("$number", color = Palette.Accent, fontWeight = FontWeight.Bold)
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(t(title), style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(4.dp))
                Text(t(body), style = MaterialTheme.typography.bodyMedium, color = Palette.Muted)
            }
        }
    }
    Spacer(Modifier.height(10.dp))
}
