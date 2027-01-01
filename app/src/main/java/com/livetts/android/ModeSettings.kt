package com.livetts.android

import android.content.Context
import android.util.Log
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.livetts.android.core.CloudChat
import com.livetts.android.ui.LivettsPalette as P
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.SmallTopAppBar
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.basic.ArrowRight
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.io.File

/**
 * 模式状态机（本地 / 云端 / 仅本次）+「模式设置」页。
 *
 * ## 与现有 CloudChat / CompanionPanel / ChatScreen 的关系（不重复造功能）
 *
 * Android 的**运行态**真源只有 [CloudChat]（进程级单例）：
 *  - `CloudChat.enabled == false` → 本地模式（`session == null`）；
 *  - `enabled && saved` → 云端模式（配置已加密保存，重启自动启用）；
 *  - `enabled && !saved` → 云端模式 · 仅本次使用（只在内存，进程退出失效）。
 *
 * 「仅本次使用」的入口仍是「设置 → 对话服务（[CompanionPanel]）」里新增表单的
 * 「仅本次使用（不保存）」按钮；本页只展示状态并给出入口跳转，不复制表单/切换逻辑。
 *
 * 本对象额外落盘一个小文件 `filesDir/inference_mode.txt`（内容 `local` / `cloud`，与鸿蒙
 * `InferenceMode` 同名同格式），记录用户在**首次引导 / 模式设置**里做的选择。它只用于：
 *  - 首启引导「选择运行方式」这一步的持久化（测试可独立验证）；
 *  - 提示「已选择云端模式，但当前未启用云端服务（未同意 / 未配置）」。
 * 真正决定对话走云端还是本地的永远是 [CloudChat.enabled]，不会出现两套真源打架。
 *
 * ## 隐私门
 * 启用云端（[enableCloud]）前必须 [PrivacyConsent.isAgreed] == true；未同意直接返回
 * [ApplyResult.NEEDS_CONSENT]，不触碰 CloudChat。切回本地不需要隐私确认（更保护隐私）。
 */
internal object ModeSettings {
    const val MODE_LOCAL: String = "local"
    const val MODE_CLOUD: String = "cloud"
    const val MODE_FILE: String = "inference_mode.txt"

    /** 与鸿蒙 `InferenceMode.CLOUD_PRIVACY_*` 同义的联网确认文案（引导页与设置页共用）。 */
    const val CLOUD_PRIVACY_TITLE: String = "开启云端模式？"
    const val CLOUD_PRIVACY_MESSAGE: String =
        "开启后，你的对话内容会发送给你配置的第三方云端服务商，用于生成回复。请勿在对话中输入敏感个人信息。" +
            "你可以随时在「模式设置」中切回本地模式。"
    const val CLOUD_PRIVACY_CANCEL: String = "取消"
    const val CLOUD_PRIVACY_ACCEPT: String = "我已知晓并开启"

    private const val TAG: String = "LivettsMode"

    /** 纯 JVM 单测里 android.util.Log 是未实现的桩；日志失败绝不能影响业务逻辑。 */
    private fun plog(msg: String) {
        runCatching { Log.i(TAG, msg) }
    }

    enum class Mode { LOCAL, CLOUD_SAVED, CLOUD_ONCE }

    /** 纯函数决策：启用云端前需要做什么（可 JVM 单测，不触碰 Keystore / 网络）。 */
    enum class CloudEnablePlan { ALREADY_ON, ACTIVATE, NEEDS_CONSENT, NEEDS_CONFIG }

    enum class ApplyResult { OK, NEEDS_CONSENT, NEEDS_CONFIG, BUSY, FAILED }

    data class Status(
        val mode: Mode,
        val model: String,
        val profileName: String,
        val host: String,
        val savedProfiles: Int,
        val preferred: String,
        val consent: Boolean,
        val generating: Boolean,
    )

    private fun modeFile(ctx: Context): File = File(ctx.filesDir, MODE_FILE)

    private fun readRaw(ctx: Context): String = try {
        val f = modeFile(ctx)
        if (f.isFile) f.readText(Charsets.UTF_8).trim().lowercase() else ""
    } catch (e: Exception) {
        plog("read $MODE_FILE failed: ${e.message}")
        ""
    }

    /** 落盘的运行方式选择（`local` / `cloud`）；不存在 / 内容非法 → `local`（与鸿蒙一致）。 */
    fun savedChoice(ctx: Context): String {
        val raw = readRaw(ctx)
        return if (raw == MODE_CLOUD || raw == MODE_LOCAL) raw else MODE_LOCAL
    }

    /** 磁盘上是否存在一次合法选择（首次引导 / 模式设置写入过）。 */
    fun hasChoice(ctx: Context): Boolean {
        val raw = readRaw(ctx)
        return raw == MODE_CLOUD || raw == MODE_LOCAL
    }

    /** 写运行方式选择（`local` / `cloud`）。返回是否写盘成功。 */
    fun writeChoice(ctx: Context, mode: String): Boolean {
        if (mode != MODE_LOCAL && mode != MODE_CLOUD) return false
        return try {
            val f = modeFile(ctx)
            f.parentFile?.mkdirs()
            f.writeText(mode + "\n", Charsets.UTF_8)
            true
        } catch (e: Exception) {
            plog("write $MODE_FILE failed: ${e.message}")
            false
        }
    }

    fun clearChoice(ctx: Context): Boolean = try {
        val f = modeFile(ctx)
        !f.exists() || f.delete()
    } catch (e: Exception) {
        plog("clear $MODE_FILE failed: ${e.message}")
        false
    }

    /** 由 CloudChat 的两个内存标志推导当前生效模式（唯一真源）。 */
    fun deriveMode(enabled: Boolean, saved: Boolean): Mode = when {
        !enabled -> Mode.LOCAL
        saved -> Mode.CLOUD_SAVED
        else -> Mode.CLOUD_ONCE
    }

    fun modeLabel(mode: Mode): String = when (mode) {
        Mode.LOCAL -> "本地模式"
        Mode.CLOUD_SAVED -> "云端模式（已保存配置）"
        Mode.CLOUD_ONCE -> "云端模式（仅本次使用）"
    }

    fun modeShortLabel(mode: Mode): String = when (mode) {
        Mode.LOCAL -> "本地模式"
        Mode.CLOUD_SAVED -> "云端模式"
        Mode.CLOUD_ONCE -> "云端模式 · 仅本次"
    }

    fun modeDescription(mode: Mode): String = when (mode) {
        Mode.LOCAL ->
            "完全离线运行：对话由端侧模型在本机生成，语音在本机合成；已保存的云端配置仍加密保留。"
        Mode.CLOUD_SAVED ->
            "对话发往你配置的第三方云端模型；配置已加密保存，重启后自动启用；云端不可用时不会自动切换，可随时在「模式设置」切回本地模式。"
        Mode.CLOUD_ONCE ->
            "对话发往你配置的第三方云端模型；仅本次运行有效，不写盘，进程退出后失效。"
    }

    /**
     * 纯函数：决定「启用云端」需要做什么。
     *  - 未同意隐私政策 → [CloudEnablePlan.NEEDS_CONSENT]（隐私门，优先于一切）；
     *  - 已经是云端模式 → [CloudEnablePlan.ALREADY_ON]；
     *  - 没有已保存的云端配置 → [CloudEnablePlan.NEEDS_CONFIG]（需先在「对话服务」新增）；
     *  - 否则 → [CloudEnablePlan.ACTIVATE]（激活已保存配置）。
     */
    fun planCloudEnable(agreed: Boolean, enabled: Boolean, savedIds: List<String>): CloudEnablePlan = when {
        !agreed -> CloudEnablePlan.NEEDS_CONSENT
        enabled -> CloudEnablePlan.ALREADY_ON
        savedIds.isEmpty() -> CloudEnablePlan.NEEDS_CONFIG
        else -> CloudEnablePlan.ACTIVATE
    }

    /** 读内存态（主线程安全：只读 CloudChat 的 volatile 字段与 filesDir 小文件）。 */
    fun status(ctx: Context): Status {
        val mode = deriveMode(CloudChat.enabled, CloudChat.saved)
        return Status(
            mode = mode,
            model = CloudChat.modelName,
            profileName = CloudChat.currentProfileName,
            host = CloudChat.currentEndpointHost,
            savedProfiles = CloudChat.listProfiles().size,
            preferred = savedChoice(ctx),
            consent = PrivacyConsent.isAgreed(ctx),
            generating = CloudChat.generating,
        )
    }

    /**
     * 启用云端模式（**IO 线程调用**，可能触达 Keystore / 加密存储）。
     * 未同意 → [ApplyResult.NEEDS_CONSENT]（不触碰 CloudChat）；无已保存配置 → [ApplyResult.NEEDS_CONFIG]；
     * 已有配置 → 激活当前 active 或第一条已保存配置，并落盘运行方式 `cloud`。
     */
    fun enableCloud(ctx: Context): ApplyResult {
        val profiles = CloudChat.listProfiles()
        return when (planCloudEnable(PrivacyConsent.isAgreed(ctx), CloudChat.enabled, profiles.map { it.id })) {
            CloudEnablePlan.NEEDS_CONSENT -> ApplyResult.NEEDS_CONSENT
            CloudEnablePlan.NEEDS_CONFIG -> ApplyResult.NEEDS_CONFIG
            CloudEnablePlan.ALREADY_ON -> if (writeChoice(ctx, MODE_CLOUD)) ApplyResult.OK else ApplyResult.FAILED
            CloudEnablePlan.ACTIVATE -> try {
                val target = profiles.firstOrNull { it.id == CloudChat.currentProfileId } ?: profiles.first()
                CloudChat.switchProfile(ctx, target.id)
                if (writeChoice(ctx, MODE_CLOUD)) ApplyResult.OK else ApplyResult.FAILED
            } catch (e: IllegalStateException) {
                plog("enableCloud busy: ${e.message}")
                ApplyResult.BUSY
            } catch (e: Exception) {
                plog("enableCloud failed: ${e.message}")
                ApplyResult.FAILED
            }
        }
    }

    /**
     * 切回本地模式（**IO 线程调用**；保留已保存的云端配置）。
     * `useLocal` 默认委托 [CloudChat.useLocal]；单测可注入替身，避免触碰 Android Keystore。
     */
    fun enableLocal(ctx: Context, useLocal: (Context) -> Unit = { CloudChat.useLocal(it) }): ApplyResult {
        return try {
            useLocal(ctx)
            if (writeChoice(ctx, MODE_LOCAL)) ApplyResult.OK else ApplyResult.FAILED
        } catch (e: IllegalStateException) {
            plog("enableLocal busy: ${e.message}")
            ApplyResult.BUSY
        } catch (e: Exception) {
            plog("enableLocal failed: ${e.message}")
            ApplyResult.FAILED
        }
    }

    /** 设置页「模式设置」入口的摘要行（只读内存态 + 小文件）。 */
    fun summary(ctx: Context): String {
        val s = status(ctx)
        val base = when (s.mode) {
            Mode.LOCAL -> "当前：本地模式 · 对话在本机运行"
            Mode.CLOUD_SAVED -> "当前：云端模式（已保存配置）· " + s.model.ifBlank { "未命名模型" }
            Mode.CLOUD_ONCE -> "当前：云端模式（仅本次使用）· " + s.model.ifBlank { "未命名模型" }
        }
        return when {
            !s.consent -> base + " · 未同意隐私政策，云端能力已停用"
            s.preferred == MODE_CLOUD && s.mode == Mode.LOCAL ->
                base + " · 已选云端模式但尚未启用（未配置或已切回）"
            else -> base
        }
    }
}

// ============================================================================
// 页面：设置 → 模式设置
// ============================================================================

@Composable
internal fun ModeSettingsScreen(
    onBack: () -> Unit,
    onOpenCloudSettings: () -> Unit,
    onOpenPrivacy: () -> Unit,
) {
    val ctx = LocalContext.current.applicationContext
    val colors = MiuixTheme.colorScheme
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf(ModeSettings.status(ctx)) }
    var busy by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf("") }
    var noteIsError by remember { mutableStateOf(false) }
    var confirmCloud by remember { mutableStateOf(false) }

    fun refresh() {
        status = ModeSettings.status(ctx)
    }

    fun applyLocal() {
        if (busy) return
        if (status.mode == ModeSettings.Mode.LOCAL) {
            note = "当前已是本地模式"
            noteIsError = false
            return
        }
        busy = true
        note = "正在切换…"
        noteIsError = false
        scope.launch {
            val r = withContext(Dispatchers.IO) { ModeSettings.enableLocal(ctx) }
            busy = false
            refresh()
            note = when (r) {
                ModeSettings.ApplyResult.OK -> "已切换为本地模式（已保存的云端配置仍保留）"
                ModeSettings.ApplyResult.BUSY -> "当前正在回复或播放，请稍后再切换"
                else -> "切换失败，请稍后重试"
            }
            noteIsError = r != ModeSettings.ApplyResult.OK
        }
    }

    fun requestCloud() {
        if (busy) return
        if (!status.consent) {
            note = "需先同意隐私政策才能启用云端模式"
            noteIsError = true
            return
        }
        if (status.mode != ModeSettings.Mode.LOCAL) {
            note = "当前已是云端模式"
            noteIsError = false
            return
        }
        confirmCloud = true
    }

    fun applyCloud() {
        confirmCloud = false
        if (busy) return
        busy = true
        note = "正在切换…"
        noteIsError = false
        scope.launch {
            val r = withContext(Dispatchers.IO) { ModeSettings.enableCloud(ctx) }
            busy = false
            refresh()
            note = when (r) {
                ModeSettings.ApplyResult.OK -> "已切换为云端模式 · 当前模型 " + status.model.ifBlank { "—" }
                ModeSettings.ApplyResult.NEEDS_CONSENT -> "需先同意隐私政策才能启用云端模式"
                ModeSettings.ApplyResult.NEEDS_CONFIG ->
                    "尚未配置云端服务：请先到「设置 → 对话服务」新增并保存配置，再回到这里启用"
                ModeSettings.ApplyResult.BUSY -> "当前正在回复或播放，请稍后再切换"
                else -> "切换失败，请稍后重试"
            }
            noteIsError = r != ModeSettings.ApplyResult.OK
        }
    }

    Scaffold(
        topBar = {
            SmallTopAppBar(
                title = "模式设置",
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
                SmallTitle("当前状态")
                Card(insideMargin = PaddingValues(16.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "当前生效模式",
                                fontSize = 13.sp,
                                color = colors.onSurfaceVariantSummary,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                if (status.consent) "隐私已同意" else "隐私未同意",
                                fontSize = 13.sp,
                                color = if (status.consent) colors.primary else colors.error,
                            )
                        }
                        Text(
                            ModeSettings.modeLabel(status.mode),
                            fontSize = 22.sp,
                            fontWeight = FontWeight.Medium,
                            color = colors.onSurface,
                        )
                        Text(
                            ModeSettings.modeDescription(status.mode),
                            fontSize = 13.sp,
                            lineHeight = 20.sp,
                            color = colors.onSurfaceSecondary,
                        )
                        HorizontalDivider(Modifier.padding(vertical = 4.dp))
                        ModeInfoRow("云端配置", cloudConfigLine(status))
                        ModeInfoRow("当前模型", status.model.ifBlank { "—" })
                        ModeInfoRow("接口主机", status.host.ifBlank { "—" })
                        ModeInfoRow(
                            "隐私同意",
                            if (status.consent) {
                                "已同意（政策版本 v${PrivacyConsent.POLICY_VERSION}）"
                            } else {
                                "未同意（云端能力已停用，仅本地可用）"
                            },
                            if (status.consent) colors.primary else colors.error,
                        )
                    }
                }

                if (status.preferred == ModeSettings.MODE_CLOUD && status.mode == ModeSettings.Mode.LOCAL) {
                    Card(insideMargin = PaddingValues(16.dp)) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                "已选择云端模式，但当前未启用",
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                                color = colors.onSurface,
                            )
                            Text(
                                if (!status.consent) {
                                    "你还没有同意隐私政策，或已撤回同意。同意后才能启用云端；当前实际使用本地模型。"
                                } else {
                                    "还没有可用的云端配置。请到「设置 → 对话服务」新增并保存配置，再回到这里启用；当前实际使用本地模型。"
                                },
                                fontSize = 13.sp,
                                lineHeight = 20.sp,
                                color = colors.onSurfaceSecondary,
                            )
                            if (!status.consent) {
                                TextButton(text = "去「隐私与协议」查看并同意", onClick = onOpenPrivacy)
                            }
                        }
                    }
                }

                SmallTitle("选择模式")
                ModeOption(
                    title = "本地模式",
                    desc = "完全离线、隐私最好：端侧模型 + 本机语音合成，对话与语音都在本机完成。",
                    selected = status.mode == ModeSettings.Mode.LOCAL,
                    badge = "推荐",
                    enabled = !busy,
                    onClick = { applyLocal() },
                )
                ModeOption(
                    title = "云端模式",
                    desc = "云端 API（需自备接口地址 / 模型 / API Key）；对话内容会发送给你配置的第三方服务商，请勿输入敏感信息。",
                    selected = status.mode != ModeSettings.Mode.LOCAL,
                    badge = if (!status.consent) "需同意隐私政策" else null,
                    enabled = !busy,
                    onClick = { requestCloud() },
                )
                if (!status.consent) {
                    Text(
                        "未同意隐私政策：云端模式、联网工具与在线语音识别不可用。",
                        fontSize = 13.sp,
                        color = colors.error,
                    )
                }

                SmallTitle("仅本次使用")
                Card(insideMargin = PaddingValues(16.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            "云端模式 · 仅本次使用（不保存）",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                            color = colors.onSurface,
                        )
                        Text(
                            "在「设置 → 对话服务 → 新增配置」里点「仅本次使用（不保存）」：只在本次运行生效，" +
                                "不写入加密存储，进程退出后失效；已保存的配置列表不受影响。",
                            fontSize = 13.sp,
                            lineHeight = 20.sp,
                            color = colors.onSurfaceSecondary,
                        )
                        TextButton(text = "去「对话服务」配置", onClick = onOpenCloudSettings)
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

                SmallTitle("能力清单")
                Text(
                    "本地能力在两种模式下都可用；云端能力需要先同意隐私政策，并完成对应配置/开关。",
                    fontSize = 13.sp,
                    lineHeight = 20.sp,
                    color = colors.onSurfaceVariantSummary,
                )
                capabilityRows(status).forEach { row ->
                    Card(insideMargin = PaddingValues(14.dp)) {
                        Row(verticalAlignment = Alignment.Top) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    row.label,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = colors.onSurface,
                                )
                                Text(
                                    row.desc,
                                    fontSize = 12.sp,
                                    lineHeight = 18.sp,
                                    color = colors.onSurfaceSecondary,
                                    modifier = Modifier.padding(top = 3.dp),
                                )
                            }
                            Column(
                                horizontalAlignment = Alignment.End,
                                modifier = Modifier.padding(start = 10.dp),
                            ) {
                                Text(row.badge, fontSize = 12.sp, color = row.tint)
                                Text(
                                    row.requirement,
                                    fontSize = 12.sp,
                                    color = colors.onSurfaceVariantSummary,
                                    modifier = Modifier.padding(top = 3.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (confirmCloud) {
        Dialog(onDismissRequest = {
            confirmCloud = false
            note = "已取消，未开启云端模式"
            noteIsError = false
        }) {
            Card(insideMargin = PaddingValues(20.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Text(
                        ModeSettings.CLOUD_PRIVACY_TITLE,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Medium,
                        color = colors.onSurface,
                    )
                    Text(
                        ModeSettings.CLOUD_PRIVACY_MESSAGE,
                        fontSize = 13.sp,
                        lineHeight = 20.sp,
                        color = colors.onSurfaceSecondary,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(text = ModeSettings.CLOUD_PRIVACY_CANCEL, onClick = {
                            confirmCloud = false
                            note = "已取消，未开启云端模式"
                            noteIsError = false
                        })
                        TextButton(text = ModeSettings.CLOUD_PRIVACY_ACCEPT, onClick = { applyCloud() })
                    }
                }
            }
        }
    }
}

private fun cloudConfigLine(s: ModeSettings.Status): String = when {
    s.mode == ModeSettings.Mode.CLOUD_ONCE -> "仅本次使用（不保存）"
    s.profileName.isNotBlank() -> s.profileName
    s.mode == ModeSettings.Mode.CLOUD_SAVED -> "已保存 " + s.savedProfiles + " 个配置"
    s.savedProfiles > 0 -> "已保存 " + s.savedProfiles + " 个配置（当前未启用）"
    else -> "未配置"
}

@Composable
private fun ModeInfoRow(label: String, value: String, valueColor: Color = Color.Unspecified) {
    val colors = MiuixTheme.colorScheme
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            label,
            fontSize = 13.sp,
            color = colors.onSurfaceVariantSummary,
            modifier = Modifier.weight(1f),
        )
        Text(
            value,
            fontSize = 13.sp,
            color = if (valueColor == Color.Unspecified) colors.onSurfaceSecondary else valueColor,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ModeOption(
    title: String,
    desc: String,
    selected: Boolean,
    badge: String?,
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
                fontSize = 16.sp,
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
        if (selected && badge != null) {
            Text(badge, fontSize = 12.sp, color = colors.onSurfaceVariantSummary)
        }
    }
}

internal data class CapabilityRow(
    val label: String,
    val desc: String,
    val badge: String,
    val tint: Color,
    val requirement: String,
)

@Composable
private fun capabilityRows(s: ModeSettings.Status): List<CapabilityRow> {
    val colors = MiuixTheme.colorScheme
    val ok = colors.primary
    val blocked = colors.error
    val needConsent = "需同意隐私政策"
    return listOf(
        CapabilityRow(
            "端侧对话（GGUF 模型）",
            "本机运行、完全离线；云端模式下也可随时切回本地。",
            "可用", ok, "本地能力",
        ),
        CapabilityRow(
            "本机语音合成（VITS）",
            "回复在本机合成并朗读；云端模式下语音仍在本机合成。",
            "可用", ok, "本地能力",
        ),
        CapabilityRow(
            "角色形象（Live2D / PMX）",
            "内置示例角色与自导入外观，均在本机渲染。",
            "可用", ok, "本地能力",
        ),
        CapabilityRow(
            "角色提醒",
            "系统闹钟 + 通知，不依赖网络。",
            "可用", ok, "本地能力",
        ),
        CapabilityRow(
            "本地语音输入",
            "系统端侧识别（设备支持时），不联网。",
            "可用", ok, "本地能力",
        ),
        CapabilityRow(
            "云端对话",
            "你配置的第三方云端模型（OpenAI 兼容接口）；需同意隐私政策并在「对话服务」配置后启用。",
            when {
                !s.consent -> needConsent
                s.mode != ModeSettings.Mode.LOCAL -> "已启用"
                else -> "可开启"
            },
            if (!s.consent) blocked else ok,
            "云端专属",
        ),
        CapabilityRow(
            "在线语音识别",
            "端侧识别不可用时才使用系统语音服务；每次使用前仍需你单独确认。",
            if (!s.consent) needConsent else "需逐次确认",
            if (!s.consent) blocked else colors.onSurfaceVariantSummary,
            "云端专属",
        ),
        CapabilityRow(
            "联网工具（天气 / 百科 / 汇率）",
            "由「联网工具」面板管理；需同意隐私政策并开启对应工具后才会请求数据源。",
            if (!s.consent) needConsent else "见「联网工具」",
            if (!s.consent) blocked else colors.onSurfaceVariantSummary,
            "云端专属",
        ),
    )
}
