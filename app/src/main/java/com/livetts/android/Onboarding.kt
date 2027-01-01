package com.livetts.android

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.livetts.android.core.CloudChat
import com.livetts.android.ui.LivettsPalette as P
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTopAppBar
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 首次启动引导（对齐鸿蒙 Onboarding + PrivacyGate + OnboardingMode 的 Android 合并流程）。
 *
 * 三步（全部可滚动，小屏 / 大字号可用）：
 *  1. **欢迎**：为什么模型要单独准备、需要准备哪两样文件、AI 生成说明（对应 Onboarding.ets 三屏的精简）；
 *  2. **隐私保护提示**：逐条说明本地数据 / 系统能力 / AI 内容 / Live2D 运行时；《隐私政策》《用户协议》
 *     是真可点的链接（打开全文页，返回仍在引导）；「同意并继续」写入 `privacy_agreed.txt = 3`；
 *     「暂不同意，仅使用本地模式」不写同意标记，仅本地功能可用（云端能力保持停用）；
 *  3. **选择运行方式**：本地模式（默认推荐）/ 云端模式（必须先同意隐私政策）；完成后写
 *     `inference_mode.txt` 与 `onboarding_seen.txt`，真正启用云端仍走 [ModeSettings.enableCloud]
 *     （与「模式设置」页同一套逻辑，不重复造功能）。
 *
 * 由 MainActivity 在首启（`onboarding_seen.txt` 不存在）、政策版本变更（[PrivacyConsent.needsReconsent]）
 * 或设置页「首次引导」重看时挂载；完成后回调 [onFinished]（可携带一条提示，由宿主 Toast 显示）。
 *
 * 注意：本文件不使用 `LaunchedEffect(状态)` 之类的写法（RC03 release D8 VerifyError 的教训）；
 * 只有 `rememberCoroutineScope().launch` 用于「保存并完成」这种用户点击触发的异步 IO。
 */
@Composable
internal fun OnboardingFlow(
    replay: Boolean,
    staleConsent: Boolean,
    onFinished: (notice: String?) -> Unit,
) {
    val ctx = LocalContext.current.applicationContext
    val colors = MiuixTheme.colorScheme
    val scope = rememberCoroutineScope()

    var step by rememberSaveable { mutableIntStateOf(if (staleConsent) 1 else 0) }
    var agreed by remember { mutableStateOf(PrivacyConsent.isAgreed(ctx)) }
    // 空串 = 未打开全文（不用可空 String 做 rememberSaveable，避免 Bundle 保存 null 的边界）
    var docKey by rememberSaveable { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    var noteIsError by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }

    val initialMode = remember {
        val actualCloud = ModeSettings.status(ctx).mode != ModeSettings.Mode.LOCAL
        val wantCloud = actualCloud || ModeSettings.savedChoice(ctx) == ModeSettings.MODE_CLOUD
        if (agreed && wantCloud) ModeSettings.MODE_CLOUD else ModeSettings.MODE_LOCAL
    }
    var mode by rememberSaveable { mutableStateOf(initialMode) }
    val savedCloudCount = remember { CloudChat.listProfiles().size }

    // 全文页（从隐私提示里的链接进入；返回回到引导，不离开本流程）
    val doc = LegalDoc.fromKey(docKey)
    if (doc != null) {
        LegalDocScreen(doc = doc, onBack = { docKey = "" })
        return
    }

    fun finish() {
        if (busy) return
        busy = true
        note = ""
        noteIsError = false
        scope.launch {
            val target = if (mode == ModeSettings.MODE_CLOUD && agreed) ModeSettings.MODE_CLOUD else ModeSettings.MODE_LOCAL
            var notice: String? = null
            val r = withContext(Dispatchers.IO) {
                if (target == ModeSettings.MODE_CLOUD) ModeSettings.enableCloud(ctx) else ModeSettings.enableLocal(ctx)
            }
            if (target == ModeSettings.MODE_CLOUD) {
                when (r) {
                    ModeSettings.ApplyResult.OK ->
                        notice = "已启用云端模式 · 当前模型 " + CloudChat.modelName.ifBlank { "—" }
                    ModeSettings.ApplyResult.NEEDS_CONSENT -> {
                        withContext(Dispatchers.IO) { ModeSettings.writeChoice(ctx, ModeSettings.MODE_LOCAL) }
                        notice = "需先同意隐私政策才能启用云端模式，已先使用本地模式"
                    }
                    ModeSettings.ApplyResult.NEEDS_CONFIG -> {
                        withContext(Dispatchers.IO) { ModeSettings.writeChoice(ctx, ModeSettings.MODE_LOCAL) }
                        notice = "尚未配置云端服务：已先使用本地模式；请到「设置 → 模式设置」查看并配置云端服务"
                    }
                    ModeSettings.ApplyResult.BUSY -> {
                        withContext(Dispatchers.IO) { ModeSettings.writeChoice(ctx, ModeSettings.MODE_LOCAL) }
                        notice = "当前正在回复或播放，已先使用本地模式；稍后可在「设置 → 模式设置」切换"
                    }
                    else -> {
                        withContext(Dispatchers.IO) { ModeSettings.writeChoice(ctx, ModeSettings.MODE_LOCAL) }
                        notice = "启用云端失败，已先使用本地模式；可在「设置 → 模式设置」重试"
                    }
                }
            } else {
                if (r != ModeSettings.ApplyResult.OK) {
                    notice = "已选择本地模式，但保存失败（下次启动会再询问）"
                }
            }
            val seen = withContext(Dispatchers.IO) { PrivacyConsent.markOnboardingDone(ctx) }
            if (!seen) {
                notice = listOfNotNull(notice, "引导完成状态保存失败（下次启动会再次显示引导）").joinToString("；")
            }
            busy = false
            onFinished(notice)
        }
    }

    Scaffold(
        topBar = { SmallTopAppBar(title = if (replay) "首次引导 · 重新查看" else "首次设置") },
        containerColor = colors.surface,
    ) { innerPadding ->
        Box(
            Modifier.padding(innerPadding).fillMaxSize(),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 760.dp)
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // ---- 步骤指示 ----
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        "第 " + (step + 1) + " 步 / 共 3 步",
                        fontSize = 13.sp,
                        color = colors.onSurfaceVariantSummary,
                        modifier = Modifier.weight(1f),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (i in 0..2) {
                            Box(
                                Modifier
                                    .size(width = if (i == step) 18.dp else 6.dp, height = 6.dp)
                                    .background(
                                        if (i == step) colors.primary else colors.dividerLine,
                                        RoundedCornerShape(3.dp),
                                    ),
                            )
                        }
                    }
                }

                if (step == 0) {
                    // ---------------- 步骤 1：欢迎 ----------------
                    Text(
                        "欢迎使用 LiveTTS",
                        fontSize = 24.sp,
                        fontWeight = FontWeight.Medium,
                        color = colors.onSurface,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                    Text(
                        "本地优先的角色对话应用。三步完成首次设置：了解应用、阅读隐私提示、选择运行方式。",
                        fontSize = 14.sp,
                        lineHeight = 22.sp,
                        color = colors.onSurfaceSecondary,
                    )

                    WelcomeCard(
                        title = "完全在本机运行",
                        body = "默认使用本机模型对话、本机语音合成与提醒；不开启云端模式时，对话不会离开这台设备。",
                    )
                    WelcomeCard(
                        title = "需要你准备的文件",
                        body = "应用内置示例角色 HK416（Live2D）与本地语音合成模型；人格模型（.gguf）与更多角色卡（.lcard）" +
                            "由你自行准备并导入（设置 → 角色卡 / 本地模型）。",
                    )
                    WelcomeCard(
                        title = "关于 AI 生成内容",
                        body = "对话回复、主动问候与朗读语音均由人工智能模型生成，属于 AI 生成合成内容；" +
                            "内容可能不准确或不完整，仅供参考，不构成任何专业建议。",
                    )

                    if (note.isNotBlank()) {
                        Text(
                            note,
                            fontSize = 13.sp,
                            lineHeight = 20.sp,
                            color = if (noteIsError) colors.error else colors.primary,
                        )
                    }

                    Button(
                        onClick = {
                            note = ""
                            noteIsError = false
                            step = 1
                        },
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColorsPrimary(),
                    ) {
                        Text("下一步：隐私保护提示", fontSize = 15.sp)
                    }
                    TextButton(
                        text = "跳过介绍",
                        onClick = {
                            note = ""
                            noteIsError = false
                            step = 1
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                if (step == 1) {
                    // ---------------- 步骤 2：隐私保护提示 ----------------
                    Card(insideMargin = PaddingValues(16.dp)) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                if (agreed) "你已同意隐私政策（版本 v" + PrivacyConsent.POLICY_VERSION + "）" else "隐私保护提示",
                                fontSize = 20.sp,
                                fontWeight = FontWeight.Medium,
                                color = colors.onSurface,
                            )
                            if (staleConsent && !agreed) {
                                Text(
                                    "隐私政策已更新到新版本（当前版本 v" + PrivacyConsent.POLICY_VERSION + "），" +
                                        "需要重新阅读并确认后才能继续使用云端能力；不同意时仍可仅使用本地模式。",
                                    fontSize = 13.sp,
                                    lineHeight = 20.sp,
                                    color = colors.error,
                                )
                            }
                            Text(
                                if (agreed) {
                                    "你可以继续下一步；也可以随时在「设置 → 隐私与协议」中查看全文或撤回同意。"
                                } else {
                                    "开始使用前，请花一分钟了解我们如何处理你的信息。"
                                },
                                fontSize = 13.sp,
                                lineHeight = 20.sp,
                                color = colors.onSurfaceSecondary,
                            )

                            PrivacyHead("一、你的数据只保存在本机")
                            PrivacyPara(
                                "LiveTTS 默认在本机运行：不开启云端模式时，不收集、不上传你的任何个人信息。" +
                                    "对话由本机模型生成，语音在本机合成；长程记忆、每日日记、提醒设置与陪伴空间数据" +
                                    "都只保存在你的设备上。" +
                                    "应用声明 INTERNET 权限（用于可选的云端对话、联网工具与在线语音识别）；" +
                                    "只有你在「模式设置」中主动开启云端模式并同意对应功能的隐私说明后，" +
                                    "才会把必要的对话内容发送给你配置的第三方服务商；你可以随时切回本地模式。",
                            )

                            PrivacyHead("二、本机会用到的系统能力")
                            PrivacyPara(
                                "· 麦克风（语音输入）：仅在你点「语音输入」时使用；优先使用设备端侧识别，" +
                                    "端侧不可用时才在你逐次确认后使用系统在线识别。\n" +
                                    "· 文件访问（导入卡片/模型）：只读取你亲自选中的角色卡、人格模型、语音模型与外观素材。\n" +
                                    "· 通知与闹钟（定时提醒）：到你设定的时间弹出系统通知，内容只来自本机。\n" +
                                    "· 网络访问（可选的云端对话/联网工具/在线语音识别）：仅在你同意隐私政策并主动开启后，" +
                                    "访问你配置的云端端点或联网工具数据源。",
                            )
                            PrivacyPara("权限只在你实际用到对应功能时申请；即使拒绝麦克风，文字输入仍可正常使用全部功能。")

                            PrivacyHead("三、关于 AI 生成内容")
                            PrivacyPara(
                                "对话回复、主动问候与朗读语音均由人工智能模型生成，属于 AI 生成合成内容" +
                                    "（本地模式下由本机模型生成；云端模式下由你配置的第三方模型生成）。" +
                                    "生成内容可能不准确、不完整或与你预期不符，不构成任何专业建议；请自行判断。" +
                                    "本应用不提供 AI 生成内容的导出或分享。",
                            )

                            PrivacyHead("四、关于角色外观与 Live2D")
                            PrivacyPara(
                                "应用内置示例角色 HK416（Live2D）与本地语音合成模型；其他角色卡、语音模型与 2D/3D " +
                                    "外观素材均由你自行导入或制作。应用随包内置 Live2D Cubism Core（R5）与渲染框架，" +
                                    "仅在本机用于渲染 2D 角色模型，不联网、不上传；没有 2D 模型时，对话、语音朗读与 " +
                                    "3D 外观照常可用。",
                            )

                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                TextButton(text = "《隐私政策》", onClick = { docKey = LegalDoc.PRIVACY.key })
                                TextButton(text = "《用户协议》", onClick = { docKey = LegalDoc.AGREEMENT.key })
                            }
                            Text(
                                "点击「同意并继续」，表示你已阅读并同意上述政策与协议。",
                                fontSize = 12.sp,
                                lineHeight = 18.sp,
                                color = colors.onSurfaceVariantSummary,
                            )
                        }
                    }

                    if (note.isNotBlank()) {
                        Text(
                            note,
                            fontSize = 13.sp,
                            lineHeight = 20.sp,
                            color = if (noteIsError) colors.error else colors.primary,
                        )
                    }

                    if (agreed) {
                        Button(
                            onClick = {
                                note = ""
                                noteIsError = false
                                step = 2
                            },
                            modifier = Modifier.fillMaxWidth(),
                            colors = ButtonDefaults.buttonColorsPrimary(),
                        ) {
                            Text("下一步：选择运行方式", fontSize = 15.sp)
                        }
                    } else {
                        Button(
                            onClick = {
                                val ok = PrivacyConsent.agree(ctx)
                                val persisted = ok && PrivacyConsent.isAgreed(ctx)
                                if (persisted) {
                                    agreed = true
                                    note = ""
                                    noteIsError = false
                                } else {
                                    // 写盘失败也放行本次（与鸿蒙一致：不把用户永久卡在同意页）；下次启动会再问一次
                                    agreed = true
                                    val warn = "同意状态保存失败（本次仍可继续；下次启动会再次询问）"
                                    note = warn
                                    noteIsError = true
                                    Toast.makeText(ctx, warn, Toast.LENGTH_LONG).show()
                                }
                                step = 2
                            },
                            modifier = Modifier.fillMaxWidth(),
                            colors = ButtonDefaults.buttonColorsPrimary(),
                        ) {
                            Text("同意并继续", fontSize = 15.sp)
                        }
                        TextButton(
                            text = "暂不同意，仅使用本地模式",
                            onClick = {
                                PrivacyConsent.decline(ctx)
                                agreed = false
                                mode = ModeSettings.MODE_LOCAL
                                note = "已选择仅使用本地模式：云端对话、联网工具与在线语音识别已停用；" +
                                    "可随时在「设置 → 隐私与协议」中阅读并同意。"
                                noteIsError = false
                                step = 2
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    TextButton(
                        text = "上一步",
                        onClick = {
                            note = ""
                            noteIsError = false
                            step = 0
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                if (step == 2) {
                    // ---------------- 步骤 3：选择运行方式 ----------------
                    Text(
                        "选择运行方式",
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Medium,
                        color = colors.onSurface,
                    )
                    Text(
                        "之后可以在「设置 → 模式设置」查看当前状态并切换。",
                        fontSize = 13.sp,
                        lineHeight = 20.sp,
                        color = colors.onSurfaceSecondary,
                    )

                    Card(insideMargin = PaddingValues(14.dp)) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    "隐私同意状态",
                                    fontSize = 13.sp,
                                    color = colors.onSurfaceVariantSummary,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    if (agreed) "已同意 · v" + PrivacyConsent.POLICY_VERSION else "未同意 · 仅本地模式",
                                    fontSize = 13.sp,
                                    color = if (agreed) colors.primary else colors.error,
                                )
                            }
                            Text(
                                if (agreed) {
                                    "已同意隐私政策：可在下方选择云端模式（需先配置云端服务），或保持本地模式。"
                                } else {
                                    "未同意隐私政策：云端模式、联网工具与在线语音识别不可用；本地对话、语音合成与提醒照常可用。"
                                },
                                fontSize = 13.sp,
                                lineHeight = 20.sp,
                                color = colors.onSurfaceSecondary,
                            )
                            if (!agreed) {
                                TextButton(
                                    text = "阅读并同意隐私政策",
                                    onClick = {
                                        note = ""
                                        noteIsError = false
                                        step = 1
                                    },
                                )
                            }
                        }
                    }

                    OnboardingModeCard(
                        title = "本地模式",
                        badge = "推荐",
                        desc = "完全离线、隐私最好，对话与语音都在本机完成。",
                        bullets = listOf(
                            "端侧模型 + 本机语音合成，不需要账号与网络",
                            "对话不会离开这台手机",
                            "已保存的云端配置仍加密保留，可随时切换",
                        ),
                        selected = mode == ModeSettings.MODE_LOCAL,
                        enabled = !busy,
                        onClick = {
                            mode = ModeSettings.MODE_LOCAL
                            note = ""
                            noteIsError = false
                        },
                    )
                    OnboardingModeCard(
                        title = "云端模式",
                        badge = if (!agreed) "需同意隐私政策" else null,
                        desc = if (savedCloudCount > 0) {
                            "使用你配置的第三方云端模型（已保存 " + savedCloudCount + " 个配置）。"
                        } else {
                            "使用你配置的第三方云端模型；尚未配置云端服务，完成引导后需在「设置 → 模式设置」配置并启用。"
                        },
                        bullets = listOf(
                            "需自备兼容 OpenAI 的接口地址 / 模型 / API Key（设置 → 对话服务）",
                            "对话内容会发送给你配置的第三方服务商，请勿输入敏感信息",
                            "云端不可用时不会自动切换，可随时在「模式设置」切回本地",
                        ),
                        selected = mode == ModeSettings.MODE_CLOUD,
                        enabled = !busy,
                        onClick = {
                            if (!agreed) {
                                note = "需先同意隐私政策才能选择云端模式"
                                noteIsError = true
                            } else {
                                mode = ModeSettings.MODE_CLOUD
                                note = ""
                                noteIsError = false
                            }
                        },
                    )

                    if (note.isNotBlank()) {
                        Text(
                            note,
                            fontSize = 13.sp,
                            lineHeight = 20.sp,
                            color = if (noteIsError) colors.error else colors.primary,
                        )
                    }

                    Button(
                        onClick = { finish() },
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColorsPrimary(),
                    ) {
                        Text(if (busy) "正在保存…" else "完成并进入", fontSize = 15.sp)
                    }
                    Text(
                        if (mode == ModeSettings.MODE_CLOUD && agreed) {
                            "将尝试启用云端模式；若尚未配置云端服务，会先使用本地模式并提示你前往配置。"
                        } else {
                            "将使用本地模式；可随时在「设置 → 模式设置」中开启云端（需已同意隐私政策并配置云端服务）。"
                        },
                        fontSize = 12.sp,
                        lineHeight = 18.sp,
                        color = colors.onSurfaceVariantSummary,
                    )
                    TextButton(
                        text = "上一步：隐私提示",
                        onClick = {
                            note = ""
                            noteIsError = false
                            step = 1
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}

@Composable
private fun WelcomeCard(title: String, body: String) {
    val colors = MiuixTheme.colorScheme
    Card(insideMargin = PaddingValues(16.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                title,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
                color = colors.onSurface,
            )
            Text(
                body,
                fontSize = 13.sp,
                lineHeight = 20.sp,
                color = colors.onSurfaceSecondary,
            )
        }
    }
}

@Composable
private fun PrivacyHead(text: String) {
    Text(
        text,
        fontSize = 14.sp,
        fontWeight = FontWeight.Medium,
        color = MiuixTheme.colorScheme.onSurface,
        modifier = Modifier.padding(top = 10.dp),
    )
}

@Composable
private fun PrivacyPara(text: String) {
    Text(
        text,
        fontSize = 13.sp,
        lineHeight = 21.sp,
        color = MiuixTheme.colorScheme.onSurfaceSecondary,
    )
}

@Composable
private fun OnboardingModeCard(
    title: String,
    badge: String?,
    desc: String,
    bullets: List<String>,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val shape = RoundedCornerShape(18.dp)
    val bg = if (selected) P.tertiaryContainer else colors.surfaceVariant
    val line = if (selected) colors.primary else colors.dividerLine
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(bg, shape)
            .border(1.5.dp, line, shape)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                title,
                fontSize = 17.sp,
                fontWeight = FontWeight.Medium,
                color = colors.onSurface,
                modifier = Modifier.weight(1f),
            )
            if (selected) {
                Text("已选择", fontSize = 13.sp, color = colors.primary)
            } else if (badge != null) {
                Text(badge, fontSize = 13.sp, color = colors.error)
            }
        }
        Text(desc, fontSize = 13.sp, lineHeight = 20.sp, color = colors.onSurfaceSecondary)
        bullets.forEach { b ->
            Row(verticalAlignment = Alignment.Top) {
                Text("·", fontSize = 14.sp, color = colors.primary, modifier = Modifier.padding(end = 6.dp))
                Text(b, fontSize = 12.sp, lineHeight = 19.sp, color = colors.onSurfaceSecondary)
            }
        }
        if (selected && badge != null) {
            Text(badge, fontSize = 12.sp, color = colors.onSurfaceVariantSummary)
        }
    }
}
