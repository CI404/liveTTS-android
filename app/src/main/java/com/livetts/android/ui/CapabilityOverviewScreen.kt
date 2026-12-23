package com.livetts.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.livetts.android.core.ConversationController
import com.livetts.android.core.LlmSession
import com.livetts.android.core.cloud.CloudLlm
import com.livetts.android.core.cloud.CloudTools
import com.livetts.android.core.cloud.InferenceMode
import com.livetts.android.core.compliance.PrivacyConsent
import com.livetts.android.core.controls.CapabilityText
import com.livetts.android.core.controls.ControlsStore
import com.livetts.android.core.controls.UserControlsState
import com.livetts.android.core.proactive.ProactiveController
import com.livetts.android.reminder.ReminderStore
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.SmallTopAppBar
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.basic.ArrowRight
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 「能力总览」三级页（设置 → 能力总览）。
 *
 * 用户原则：「用户一定要知道自己能开什么能关什么」。本页把应用能力按「对话与联网 / 语音与互动 /
 * 关怀与记忆 / 界面与启动 / 始终开启」分组，每项显示**真实状态 + 一句话说明**：
 *  - 可开关的直接放 Switch（语音朗读=静音反向、首次 AI 语音提示、触摸互动、启动时恢复上次页面）；
 *  - 可进入设置的放跳转入口（云端对话、联网智能工具、主动关怀、角色提醒、记忆与日记）；
 *  - 本地模型状态来自 `LlmSession.status`（observer 实时刷新），云端/联网工具来自 `CloudLlm`/`CloudTools`
 *    真实配置，主动关怀/提醒来自 `ProactiveController`/`ReminderStore`；读不到的按真实失败/默认显示，不编造。
 *  - 「首次 AI 语音提示」与设置页的 Switch 读写同一个 `PrivacyConsent` 文件（`ai_voice_notice_enabled.txt`），
 *    两处状态天然一致。
 *
 * 每个开关保存失败：保持原状态（不更新本地 checked）+ 顶部红字提示（不回显成功）。
 */
@Composable
fun CapabilityOverviewScreen(
    onBack: () -> Unit,
    onOpenCloudLlm: () -> Unit,
    onOpenCloudTools: () -> Unit,
    onOpenProactive: () -> Unit,
    onOpenReminder: () -> Unit,
    onOpenMemory: () -> Unit,
    onOpenLegal: () -> Unit,
    onOpenLive2DModels: () -> Unit,
) {
    val context = LocalContext.current
    val filesDir = context.filesDir
    val colors = MiuixTheme.colorScheme

    // ---------------- 开关（读盘为准；只在写盘成功后更新 UI 状态） ----------------
    var controls by remember { mutableStateOf(ControlsStore.read(filesDir).controls) }
    var voiceNoticeEnabled by remember { mutableStateOf(PrivacyConsent.isVoiceNoticeEnabled(filesDir)) }
    val voiceNoticeAlreadyPlayed = remember { PrivacyConsent.voiceNoticeDone(filesDir) }

    // ---------------- 真实能力状态来源 ----------------
    var llmStatus by remember { mutableStateOf(LlmSession.status) }
    DisposableEffect(Unit) {
        val off = LlmSession.addObserver { s -> llmStatus = s }
        onDispose { off() }
    }
    val cloudMode = remember { InferenceMode.isCloud(context) }
    val cloudEngine = remember { runCatching { CloudLlm.get(context) }.getOrNull() }
    val cloudConfigured = cloudEngine?.configured() ?: false
    val cloudPrivacyAccepted = cloudEngine?.currentConfig()?.privacyAccepted ?: false
    val cloudReady = cloudEngine?.ready() ?: false
    val toolsConfig = remember { CloudTools.currentConfig() }
    val toolsPrivacyAccepted = toolsConfig.privacyAccepted
    val toolsEnabled = toolsConfig.enabled && toolsConfig.privacyAccepted
    val proactiveConfig = remember {
        if (!ProactiveController.isInitialized()) ProactiveController.init(filesDir)
        ProactiveController.getConfig()
    }
    val reminder = remember { ReminderStore.load(context) }
    val enabledReminderSlots = reminder.slots.count { it.enabled }
    val pendingOneShots = reminder.pending.count { !it.expired() }

    var notice by remember { mutableStateOf<String?>(null) }
    var noticeIsError by remember { mutableStateOf(false) }

    fun say(message: String, error: Boolean) {
        notice = message
        noticeIsError = error
    }

    fun onVoiceChecked(checked: Boolean) {
        val nextMuted = !checked
        if (UserControlsState.setVoiceMuted(filesDir, nextMuted)) {
            controls = controls.copy(voiceMuted = nextMuted)
            if (!nextMuted) {
                // 取消静音：重新预热 TTS 与语气词缓存（静音期间跳过了 warmVoice）。
                ConversationController.warmVoice(context)
            }
            say(
                if (nextMuted) {
                    "已保存：语音朗读已关闭（静音）。下一次朗读起不再合成或播放语音。"
                } else {
                    "已保存：语音朗读已开启。下一次朗读起恢复朗读；若首次 AI 语音提示尚未播过，会先补播一次。"
                },
                error = false,
            )
        } else {
            say("保存失败：无法写入「语音朗读」开关，请检查存储空间后重试（开关保持原状态）", error = true)
        }
    }

    fun onVoiceNoticeChecked(checked: Boolean) {
        if (PrivacyConsent.setVoiceNoticeEnabled(filesDir, checked)) {
            voiceNoticeEnabled = checked
            say(
                if (checked) {
                    "已保存：首次 AI 语音提示已开启；若尚未播过，下次朗读前会补播一次。"
                } else {
                    "已保存：首次 AI 语音提示已关闭；关闭期间不播放，也不记为已播。"
                },
                error = false,
            )
        } else {
            say("保存失败：无法写入「首次 AI 语音提示」开关，请检查存储空间后重试（开关保持原状态）", error = true)
        }
    }

    fun onTouchChecked(checked: Boolean) {
        if (UserControlsState.setTouchInteraction(filesDir, checked)) {
            controls = controls.copy(touchInteraction = checked)
            say(
                if (checked) {
                    "已保存：触摸互动已开启，轻点/长按角色恢复互动。"
                } else {
                    "已保存：触摸互动已关闭，点角色不再有任何台词或反应；输入框、对话与设置按钮不受影响。"
                },
                error = false,
            )
        } else {
            say("保存失败：无法写入「触摸互动」开关，请检查存储空间后重试（开关保持原状态）", error = true)
        }
    }

    fun onRestoreChecked(checked: Boolean) {
        if (UserControlsState.setRestoreLastScreen(filesDir, checked)) {
            controls = controls.copy(restoreLastScreen = checked)
            say(
                if (checked) {
                    "已保存：下次冷启动会回到上次停留的页面（提醒通知与调试入口优先）。"
                } else {
                    "已保存：下次冷启动从角色页开始；页面记录仍随切换更新，重新开启后按最近一次停留页面恢复。"
                },
                error = false,
            )
        } else {
            say("保存失败：无法写入「启动时恢复上次页面」开关，请检查存储空间后重试（开关保持原状态）", error = true)
        }
    }

    Scaffold(
        topBar = {
            SmallTopAppBar(
                title = "能力总览",
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = MiuixIcons.Basic.ArrowRight,
                            contentDescription = "返回",
                            modifier = Modifier.rotate(180f).size(14.dp),
                        )
                    }
                },
            )
        },
        containerColor = colors.surface,
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (notice != null) {
                Card(insideMargin = PaddingValues(horizontal = 14.dp, vertical = 10.dp)) {
                    Text(
                        text = notice!!,
                        fontSize = 12.sp,
                        color = if (noticeIsError) colors.error else colors.onSurface,
                    )
                }
            }

            // ---------------- 1. 对话与联网 ----------------
            SmallTitle("对话与联网")
            Card {
                InfoRow(
                    title = CapabilityText.TITLE_LOCAL_MODEL,
                    summary = CapabilityText.localModelStatus(
                        llmStatus.state.name,
                        llmStatus.modelName,
                        llmStatus.error,
                    ) + "\n本地模式可离线对话，需要 GGUF 模型文件；模型在「设置 → 本地模型」里选择/加载。",
                )
            }
            Card {
                LinkRow(
                    title = CapabilityText.TITLE_CLOUD_LLM,
                    summary = CapabilityText.cloudLlmStatus(
                        cloudMode = cloudMode,
                        ready = cloudReady,
                        configured = cloudConfigured,
                        privacyAccepted = cloudPrivacyAccepted,
                    ) + "\nOpenAI 兼容端点；模式、模型、API Key 与隐私确认在云端对话页设置。",
                    onClick = onOpenCloudLlm,
                )
            }
            Card {
                LinkRow(
                    title = CapabilityText.TITLE_CLOUD_TOOLS,
                    summary = CapabilityText.cloudToolsStatus(
                        enabled = toolsEnabled,
                        privacyAccepted = toolsPrivacyAccepted,
                    ) + "\n天气、时间、百科、汇率、算式、单位等联网工具；开关与数据源在联网智能页设置。",
                    onClick = onOpenCloudTools,
                )
            }

            // ---------------- 2. 语音与互动 ----------------
            SmallTitle("语音与互动")
            Card {
                LinkRow(
                    title = "Live2D 模型库",
                    summary = "外置 Live2D 模型：导入模型文件夹、重新扫描、为当前角色卡绑定或解除外观。\n" +
                        "模型保存在 App 专属外部目录（不随角色卡打包）；卡内嵌 live2d 始终优先于外部绑定。" +
                        "自动匹配 / bindings.json 的待确认绑定在模型库页确认或解除。",
                    onClick = onOpenLive2DModels,
                )
            }
            Card {
                SwitchRow(
                    title = CapabilityText.TITLE_VOICE,
                    summary = CapabilityText.voiceStatus(controls.voiceMuted) +
                        "\n开启时朗读角色回复与台词（默认开启）。关闭后静音：只显示文字气泡，" +
                        "不合成也不播放语音；文字对话、历史、记忆、提醒通知与系统闹铃不受影响。",
                    checked = !controls.voiceMuted,
                    onCheckedChange = { onVoiceChecked(it) },
                )
            }
            Card {
                SwitchRow(
                    title = CapabilityText.TITLE_VOICE_NOTICE,
                    summary = CapabilityText.voiceNoticeStatus(
                        voiceNoticeEnabled,
                        voiceNoticeAlreadyPlayed,
                    ) + "\n首次真正朗读前播一次「${PrivacyConsent.AI_VOICE_TEXT}」，默认开启。" +
                        "关闭期间不播放、也不记为已播；重新打开且尚未播过时，下次朗读前会补播一次。",
                    checked = voiceNoticeEnabled,
                    onCheckedChange = { onVoiceNoticeChecked(it) },
                )
            }
            Card {
                SwitchRow(
                    title = CapabilityText.TITLE_TOUCH,
                    summary = CapabilityText.touchStatus(controls.touchInteraction) +
                        "\n开启时轻点/长按角色会有台词与互动（默认开启）。关闭后点角色不再触发任何台词、" +
                        "语气词或实时反应；输入框、对话与设置按钮照常可用。",
                    checked = controls.touchInteraction,
                    onCheckedChange = { onTouchChecked(it) },
                )
            }

            // ---------------- 3. 关怀与记忆 ----------------
            SmallTitle("关怀与记忆")
            Card {
                LinkRow(
                    title = CapabilityText.TITLE_PROACTIVE,
                    summary = CapabilityText.proactiveStatus(
                        greetingEnabled = proactiveConfig.greetingEnabled,
                        eventEnabled = proactiveConfig.eventEnabled,
                    ) + "\n时段问候、随机小事件与安静时段；只在 App 可见时开口。点击进入主动关怀设置。",
                    onClick = onOpenProactive,
                )
            }
            Card {
                LinkRow(
                    title = CapabilityText.TITLE_REMINDER,
                    summary = CapabilityText.reminderStatus(
                        enabledSlots = enabledReminderSlots,
                        pendingOneShots = pendingOneShots,
                        loadError = reminder.error != null,
                    ) + "\n由系统闹钟拉起通知；点击查看、修改或取消提醒。",
                    onClick = onOpenReminder,
                )
            }
            Card {
                LinkRow(
                    title = CapabilityText.TITLE_MEMORY,
                    summary = "只存在本机，可在面板里逐条删除或清空。\n查看当前卡的事实、关系状态与最近 7 天日记。",
                    onClick = onOpenMemory,
                )
            }

            // ---------------- 4. 界面与启动 ----------------
            SmallTitle("界面与启动")
            Card {
                SwitchRow(
                    title = CapabilityText.TITLE_RESTORE,
                    summary = CapabilityText.restoreStatus(controls.restoreLastScreen) +
                        "\n开启后，冷启动（通过隐私确认与首次引导后）回到上次停留的页面；" +
                        "关闭则总是从角色页开始（默认关闭）。提醒通知与调试入口优先于恢复。",
                    checked = controls.restoreLastScreen,
                    onCheckedChange = { onRestoreChecked(it) },
                )
            }

            // ---------------- 5. 始终开启、不可关闭 ----------------
            SmallTitle("始终开启、不可关闭")
            Card {
                InfoRow(
                    title = CapabilityText.TITLE_AI_LABEL,
                    summary = "始终显示、不可关闭。本地/内置回复：${PrivacyConsent.AI_LABEL}；" +
                        "云端回复：${PrivacyConsent.AI_LABEL_CLOUD}。按当前模式与最近一次回复来源显示。",
                )
            }

            Text(
                text = "这些开关只保存在本机；详细数据见隐私政策。",
                fontSize = 11.sp,
                color = colors.onSurfaceVariantSummary,
            )
            TextButton(
                text = "查看隐私政策与法律条款",
                onClick = onOpenLegal,
            )
        }
    }
}

@Composable
private fun SwitchRow(
    title: String,
    summary: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    BasicComponent(
        title = title,
        summary = summary,
        endActions = {
            Switch(
                checked = checked,
                onCheckedChange = onCheckedChange,
            )
        },
    )
}

@Composable
private fun LinkRow(
    title: String,
    summary: String,
    onClick: () -> Unit,
) {
    BasicComponent(
        title = title,
        summary = summary,
        onClick = onClick,
        endActions = {
            Icon(
                imageVector = MiuixIcons.Basic.ArrowRight,
                contentDescription = null,
                modifier = Modifier.size(14.dp),
            )
        },
    )
}

@Composable
private fun InfoRow(
    title: String,
    summary: String,
) {
    BasicComponent(
        title = title,
        summary = summary,
    )
}
