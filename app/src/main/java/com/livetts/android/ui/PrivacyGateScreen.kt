package com.livetts.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.livetts.android.core.compliance.ComplianceGate
import com.livetts.android.core.compliance.GateStage
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 首次启动的隐私同意闸门（**全屏页面，不是弹窗**）。
 *
 * 在用户点「同意并继续」之前，宿主不会创建主界面 / WebView、不会排提醒、不申请权限、不发声；
 * 本页只做展示与两个真实可点的协议全文入口（可返回本页，状态由宿主保留）：
 *  - 态 0（[GateStage.PROMPT]）：说明数据只在本机、系统能力、AI 内容与角色外观，同意 / 暂不同意；
 *  - 态 1（[GateStage.DECLINED]）：未同意隐私政策无法使用本应用 +「退出应用」；仍可「重新阅读隐私提示」。
 *
 * 文案面向 Android 事实：默认本机运行；联网能力（云端对话 / 联网工具 / 在线语音识别）默认未启用，
 * 需用户主动配置并单独同意；不再写「没有网络权限」。
 */
@Composable
fun PrivacyGateScreen(
    stage: GateStage,
    onAgree: () -> Unit,
    onDecline: () -> Unit,
    onReopen: () -> Unit,
    onExit: () -> Unit,
    onOpenLegal: (LegalDoc) -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.surface)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(start = 20.dp, end = 20.dp, top = 24.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (stage == GateStage.PROMPT) {
                PromptBody(
                    onAgree = onAgree,
                    onDecline = onDecline,
                    onOpenLegal = onOpenLegal,
                )
            } else {
                DeclinedBody(onReopen = onReopen, onExit = onExit)
            }
        }
    }
}

@Composable
private fun PromptBody(
    onAgree: () -> Unit,
    onDecline: () -> Unit,
    onOpenLegal: (LegalDoc) -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    Text(
        text = ComplianceGate.TITLE,
        fontSize = 22.sp,
        fontWeight = FontWeight.Medium,
        color = colors.onSurface,
    )
    Text(
        text = "开始使用前，请花一分钟了解我们如何处理你的信息。",
        fontSize = 13.sp,
        lineHeight = 20.sp,
        color = colors.onSurfaceSecondary,
    )

    GateSection(
        title = "一、你的数据只保存在本机",
        body = "LiveTTS 默认在本机运行：对话由本机模型生成，语音在本机合成；" +
            "对话历史、长程记忆、角色状态、每日日记与提醒设置都只保存在你的设备上。" +
            "Android 版只有在你在「设置 → 云端对话」或「设置 → 联网智能」中主动配置并同意对应隐私说明后，" +
            "才会把必要的对话内容或查询词发送给你填写的第三方端点或数据源；你可以随时切回本地模式。",
    )
    GateSection(
        title = "二、本机会用到的系统能力",
        body = "· 麦克风（语音输入）：仅在你点「语音输入」时使用，把说的话转成文字；优先在本机识别、音频不落盘。" +
            "只有端侧识别不可用且你明确同意后，才会改用系统在线识别。\n" +
            "· 文件访问（导入角色卡 / 模型）：只读取你亲自选择的角色卡、人格模型与外观素材。\n" +
            "· 通知与精确闹钟（定时提醒）：到你设定的时间弹出系统通知，内容只来自本机；只在你设置提醒时申请。\n" +
            "· 网络访问：仅用于你主动开启并单独同意的云端对话、联网工具，以及经你同意的在线语音识别；" +
            "本地模式不发起网络请求。",
    )
    Text(
        text = "权限只在你实际用到对应功能时申请；即使拒绝麦克风，文字输入仍可正常使用全部功能。",
        fontSize = 12.sp,
        lineHeight = 19.sp,
        color = colors.onSurfaceVariantSummary,
        modifier = Modifier.padding(horizontal = 4.dp),
    )
    GateSection(
        title = "三、关于 AI 生成内容",
        body = "对话回复、主动问候与朗读语音均由人工智能模型生成（本地模式下由本机运行的模型生成；" +
            "联网模式下由你配置的第三方模型生成）。角色页会持续显示「AI 生成」标识并按实际产出引擎说明来源，" +
            "对话气泡内也会标注；首次朗读前还会播放一次「以下内容由人工智能生成」的语音提示（可在设置关闭，默认开启）。" +
            "本应用不提供 AI 生成内容的导出或分享。",
    )
    GateSection(
        title = "四、关于角色与 2D 外观",
        body = "应用不内置任何角色卡、人格模型或角色外观素材，均由你自行导入或制作；未导入角色卡时使用中性的默认人格。" +
            "应用随包提供本地语音合成模型与 2D 外观渲染所需的前端脚本；角色模型文件由你自行准备，请遵守其许可条款。",
    )

    Card(insideMargin = PaddingValues(horizontal = 16.dp, vertical = 10.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = "阅读完整文本",
                fontSize = 12.sp,
                color = colors.onSurfaceVariantSummary,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                GateLink("《隐私政策》") { onOpenLegal(LegalDoc.PRIVACY) }
                GateLink("《用户协议》") { onOpenLegal(LegalDoc.AGREEMENT) }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                GateLink("《AI 生成内容说明》") { onOpenLegal(LegalDoc.AI_NOTICE) }
            }
        }
    }

    Text(
        text = "点击「同意并继续」，表示你已阅读并同意上述政策与协议。",
        fontSize = 11.sp,
        lineHeight = 18.sp,
        color = colors.onSurfaceVariantSummary,
        modifier = Modifier.padding(horizontal = 4.dp),
    )
    Button(
        onClick = onAgree,
        modifier = Modifier.fillMaxWidth(),
        colors = ButtonDefaults.buttonColorsPrimary(),
    ) {
        Text(text = ComplianceGate.AGREE_LABEL, fontSize = 15.sp)
    }
    TextButton(
        text = ComplianceGate.DECLINE_LABEL,
        onClick = onDecline,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun DeclinedBody(
    onReopen: () -> Unit,
    onExit: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    Spacer(Modifier.padding(top = 24.dp))
    Text(
        text = ComplianceGate.DECLINED_TITLE,
        fontSize = 21.sp,
        fontWeight = FontWeight.Medium,
        color = colors.onSurface,
    )
    Text(
        text = ComplianceGate.DECLINED_MESSAGE,
        fontSize = 15.sp,
        lineHeight = 24.sp,
        color = colors.onSurfaceSecondary,
    )
    Text(
        text = "本应用默认在本机处理你的数据；但麦克风、文件访问、通知与提醒、可选的联网能力等，" +
            "都需要在你知晓并同意隐私政策后才能启用。",
        fontSize = 12.sp,
        lineHeight = 20.sp,
        color = colors.onSurfaceVariantSummary,
    )
    Button(
        onClick = onExit,
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp),
        colors = ButtonDefaults.buttonColorsPrimary(),
    ) {
        Text(text = ComplianceGate.EXIT_LABEL, fontSize = 15.sp)
    }
    // 不把用户逼进死路：拒绝后依然可以回来读一遍再决定。
    TextButton(
        text = ComplianceGate.REOPEN_LABEL,
        onClick = onReopen,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun GateSection(title: String, body: String) {
    val colors = MiuixTheme.colorScheme
    Card(insideMargin = PaddingValues(horizontal = 16.dp, vertical = 13.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = title,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                color = colors.onSurface,
            )
            Text(
                text = body,
                fontSize = 12.sp,
                lineHeight = 20.sp,
                color = colors.onSurfaceSecondary,
            )
        }
    }
}

@Composable
private fun GateLink(label: String, onClick: () -> Unit) {
    val colors = MiuixTheme.colorScheme
    Text(
        text = label,
        fontSize = 13.sp,
        fontWeight = FontWeight.Medium,
        color = colors.primary,
        modifier = Modifier
            .clickable(onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 8.dp),
    )
}
