package com.livetts.android.ui

import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.livetts.android.core.cloud.CLOUD_LLM_DEFAULT_BASE_URL
import com.livetts.android.core.cloud.CloudLlm
import com.livetts.android.core.cloud.CloudLlmView
import com.livetts.android.core.cloud.InferenceMode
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
 * 「云端对话」设置页（对齐 CLOUD_LLM.md §7.3 / 鸿蒙 CloudLlmSettings）。
 *
 * - 当前模式（本地 / 云端）+ 就绪状态；
 * - 端点与模型、超时（5–120 秒）、失败回落本地、工具调用 auto/prompt/off；
 * - API Key 密码框（保存进 Android Keystore；只显示已保存/清除，不回显）；
 * - 隐私说明与同意（首次 / 更换 Base URL 后必须重新确认；未同意时绝不发请求）；
 * - 环境说明（system prompt）只读预览 + 可选 override（≤8000 字，输出格式/工具/安全段始终追加）；
 * - 保存配置、测试连接（需隐私同意 + Key；超时 ≤15s）。
 *
 * 所有写入立即落盘并更新引擎内存态，对话下一轮即生效。
 */
@Composable
fun CloudLlmSettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val colors = MiuixTheme.colorScheme
    val engine = remember { CloudLlm.init(context) }
    val main = remember { Handler(Looper.getMainLooper()) }

    var view by remember { mutableStateOf(engine.view()) }
    var baseUrl by remember { mutableStateOf(view.baseUrl) }
    var model by remember { mutableStateOf(view.model) }
    var timeoutSec by remember { mutableStateOf((view.timeoutMs / 1000L).toString()) }
    var fallbackLocal by remember { mutableStateOf(view.fallbackLocal) }
    var toolMode by remember { mutableStateOf(view.toolMode) }
    var override by remember { mutableStateOf(view.systemPromptOverride) }
    var apiKeyInput by remember { mutableStateOf("") }
    var mode by remember { mutableStateOf(InferenceMode.current(context)) }
    var preview by remember { mutableStateOf(engine.previewSystemPromptFor(view.toolMode)) }
    var note by remember { mutableStateOf("") }
    var noteIsError by remember { mutableStateOf(false) }
    var showPrivacy by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }

    fun refresh() {
        view = engine.view()
        mode = InferenceMode.current(context)
        preview = engine.previewSystemPromptFor(toolMode)
    }

    fun notify(text: String, error: Boolean = false) {
        note = text
        noteIsError = error
    }

    fun statusText(v: CloudLlmView): String = when {
        v.mode != InferenceMode.CLOUD ->
            if (v.configured) "本地模式（配置已保存，切到云端模式后生效）" else "本地模式"
        !v.hasApiKey -> "未保存 API Key"
        !v.configured -> "配置不完整（请检查 Base URL / Model）"
        !v.privacyAccepted -> "未同意隐私说明"
        !v.ready -> "云端对话未就绪"
        else -> "已就绪"
    }

    /** 校验并保存草稿（配置 + 可选新 Key + override）。返回是否成功写入。 */
    fun saveDraft(): Boolean {
        val sec = timeoutSec.trim().toLongOrNull()
        if (sec == null || sec < 5 || sec > 120) {
            notify("超时需为 5–120 之间的整数秒", error = true)
            return false
        }
        val err = engine.saveConfig(
            baseUrlRaw = baseUrl,
            modelRaw = model,
            timeoutMs = sec * 1000L,
            fallbackLocal = fallbackLocal,
            toolModeRaw = toolMode,
            systemPromptOverride = override,
        )
        if (err.isNotEmpty()) {
            notify(err, error = true)
            refresh()
            return false
        }
        if (apiKeyInput.isNotBlank()) {
            val keyErr = engine.setApiKey(apiKeyInput)
            if (keyErr.isNotEmpty()) {
                notify(keyErr, error = true)
                refresh()
                return false
            }
            apiKeyInput = ""
        }
        val saved = engine.view()
        baseUrl = saved.baseUrl
        model = saved.model
        refresh()
        return true
    }

    fun onSave() {
        if (busy) return
        if (!saveDraft()) return
        val v = engine.view()
        when {
            v.configured && !v.privacyAccepted -> {
                notify("配置已保存。请阅读隐私说明并同意后再开始对话")
                showPrivacy = true
            }
            !v.hasApiKey -> notify("配置已保存；还需保存 API Key 才能使用云端对话")
            v.privacyAccepted -> notify("配置已保存，已生效")
            else -> notify("配置已保存；还需保存 API Key 才能使用云端对话")
        }
    }

    fun onSaveKey() {
        if (busy) return
        val err = engine.setApiKey(apiKeyInput)
        if (err.isNotEmpty()) {
            notify(err, error = true)
            return
        }
        apiKeyInput = ""
        refresh()
        notify("API Key 已加密保存（不回显）")
    }

    fun onClearKey() {
        if (busy) return
        engine.setApiKey("")
        apiKeyInput = ""
        refresh()
        notify("已清除保存的 API Key")
    }

    fun onTest() {
        if (busy) return
        if (!saveDraft()) return
        val v = engine.view()
        if (!v.configured) {
            notify("请先填写并保存 Base URL、Model 与 API Key", error = true)
            return
        }
        if (!v.privacyAccepted) {
            notify("测试连接前需要先同意隐私说明")
            showPrivacy = true
            return
        }
        busy = true
        notify("正在测试连接（最多 15 秒）…")
        Thread({
            val res = engine.testConnection()
            main.post {
                busy = false
                refresh()
                notify(res.message, error = !res.ok)
            }
        }, "livetts-cloud-test").start()
    }

    Scaffold(
        topBar = {
            SmallTopAppBar(
                title = "云端对话",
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
            SmallTitle("当前状态")
            Card(insideMargin = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(text = "状态：${statusText(view)}", fontSize = 14.sp, fontWeight = FontWeight.Medium)
                    Text(
                        text = "模式：" + if (mode == InferenceMode.CLOUD) "云端" else "本地" +
                            " · 端点：${view.baseUrl} · 模型：${view.model.ifEmpty { "未配置" }}",
                        fontSize = 11.sp,
                        color = colors.onSurfaceVariantSummary,
                        fontFamily = FontFamily.Monospace,
                    )
                    if (mode != InferenceMode.CLOUD) {
                        Text(
                            text = "当前是本地模式：云端对话不会发起任何请求（可先在这里保存配置/测试连接）。",
                            fontSize = 12.sp,
                            color = colors.onSurfaceVariantSummary,
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(
                            text = if (mode == InferenceMode.LOCAL) "本地模式（当前）" else "切到本地模式",
                            onClick = {
                                InferenceMode.set(context, InferenceMode.LOCAL)
                                refresh()
                                notify("已切到本地模式：对话不再走云端")
                            },
                        )
                        TextButton(
                            text = if (mode == InferenceMode.CLOUD) "云端模式（当前）" else "切到云端模式",
                            onClick = {
                                InferenceMode.set(context, InferenceMode.CLOUD)
                                refresh()
                                notify("已切到云端模式：满足配置/Key/隐私同意后对话走云端")
                            },
                        )
                    }
                    Text(
                        text = "推理方式：本地模式完全离线（本地模型 + 本地 TTS）；云端模式把对话发送给你填写的第三方端点，" +
                            "云端失败时可按下方开关回落本地。切回本地模式立即停止云端与联网工具请求。",
                        fontSize = 11.sp,
                        color = colors.onSurfaceVariantSummary,
                    )
                }
            }

            SmallTitle("端点与模型")
            Card(insideMargin = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    CloudField(
                        label = "Base URL（只允许 https；默认 $CLOUD_LLM_DEFAULT_BASE_URL）",
                        value = baseUrl,
                        onValueChange = { baseUrl = it },
                        placeholder = CLOUD_LLM_DEFAULT_BASE_URL,
                        monospace = true,
                    )
                    CloudField(
                        label = "Model（1–128 字符，允许字母数字与 . _ : / @ + -）",
                        value = model,
                        onValueChange = { model = it },
                        placeholder = "例如 gpt-4o-mini / deepseek-chat",
                        monospace = true,
                    )
                    CloudField(
                        label = "超时（秒，5–120）",
                        value = timeoutSec,
                        onValueChange = { raw ->
                            timeoutSec = raw.filter { it.isDigit() }.take(3)
                        },
                        placeholder = "30",
                        monospace = true,
                    )
                    BasicComponent(
                        title = "云端失败自动回落本地",
                        summary = "失败/超时/断网/空回复时切回本地模型回复（提示「云端失败，已切本地」）；" +
                            "用户取消、门控关闭或本地模型未就绪不回落",
                        endActions = {
                            Switch(
                                checked = fallbackLocal,
                                onCheckedChange = { fallbackLocal = it },
                            )
                        },
                    )
                }
            }

            SmallTitle("API Key（只存本机 Keystore）")
            Card(insideMargin = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = if (view.hasApiKey) "API Key：已保存（不回显）" else "API Key：未保存",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = engine.keyStorageNote() + "；不写入配置、日志或气泡，只在发请求时作为 Authorization 头发送。",
                        fontSize = 11.sp,
                        color = colors.onSurfaceVariantSummary,
                    )
                    CloudField(
                        label = "输入新的 API Key（密码框；留空保持不变）",
                        value = apiKeyInput,
                        onValueChange = { apiKeyInput = it },
                        placeholder = "sk-…",
                        password = true,
                        monospace = true,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(text = "保存 Key", onClick = { onSaveKey() })
                        TextButton(text = "清除已保存的 Key", onClick = { onClearKey() })
                    }
                    Text(
                        text = "Android 端使用 Android Keystore AES-256-GCM 加密（别名 livetts_cloud_llm_key_v1），" +
                            "SharedPreferences 只存密文与随机 IV；Keystore 不可用时不会降级明文保存。",
                        fontSize = 11.sp,
                        color = colors.onSurfaceVariantSummary,
                    )
                }
            }

            SmallTitle("工具调用")
            Card(insideMargin = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "当前：" + when (toolMode) {
                            "prompt" -> "仅提示词（不发送 tools）"
                            "off" -> "关闭"
                            else -> "自动（已开启联网智能时发送 tools；端点不支持会降级提示词注入一次）"
                        },
                        fontSize = 13.sp,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(
                            text = if (toolMode == "auto") "自动（当前）" else "自动",
                            onClick = {
                                toolMode = "auto"
                                preview = engine.previewSystemPromptFor(toolMode)
                            },
                        )
                        TextButton(
                            text = if (toolMode == "prompt") "仅提示词（当前）" else "仅提示词",
                            onClick = {
                                toolMode = "prompt"
                                preview = engine.previewSystemPromptFor(toolMode)
                            },
                        )
                        TextButton(
                            text = if (toolMode == "off") "关闭（当前）" else "关闭",
                            onClick = {
                                toolMode = "off"
                                preview = engine.previewSystemPromptFor(toolMode)
                            },
                        )
                    }
                    Text(
                        text = "自动：模型通过 OpenAI tools 发起 weather / time / wiki / fx / calc / unit 调用，" +
                            "工具结果作为事实回传，最多 2 轮；仅提示词：先查询并把结果注入 system 上下文；" +
                            "关闭：不发 tools、不注入、不执行工具。需在「联网智能」里开启总开关与对应工具。",
                        fontSize = 11.sp,
                        color = colors.onSurfaceVariantSummary,
                    )
                }
            }

            SmallTitle("隐私说明")
            Card(insideMargin = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = engine.privacyMessageFor(baseUrl, model),
                        fontSize = 12.sp,
                        color = colors.onSurfaceVariantSummary,
                    )
                    Text(
                        text = if (view.privacyAccepted) {
                            "隐私说明：已同意（更换 Base URL 会自动重置，需要重新确认）。"
                        } else {
                            "隐私说明：未同意 —— 未同意时不会发送任何云端请求。"
                        },
                        fontSize = 12.sp,
                        color = if (view.privacyAccepted) colors.primary else colors.error,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(
                            text = "阅读并同意隐私说明",
                            onClick = { showPrivacy = true },
                        )
                        if (view.privacyAccepted) {
                            TextButton(
                                text = "撤销同意（停止云端发送）",
                                onClick = {
                                    engine.revokePrivacy()
                                    refresh()
                                    notify("已撤销隐私同意：云端发送已停止（Key 保留）")
                                },
                            )
                        }
                    }
                    Text(
                        text = "本应用不运营任何中转服务器，只直连你填写的端点。发送内容：完整 system prompt（人格/环境/格式/工具/安全）、" +
                            "时间情境、本轮用户消息、tools schema；开启联网智能时还包括工具查询参数与结果。不发送历史对话、设备标识或本地文件。",
                        fontSize = 11.sp,
                        color = colors.onSurfaceVariantSummary,
                    )
                }
            }

            SmallTitle("环境说明（system prompt）")
            Card(insideMargin = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "只读预览：实际发送的完整 system prompt（人格 + 环境/身份 + 输出格式 + 工具段 + 事实与安全）。" +
                            "切换工具模式即时更新；保存后生效。",
                        fontSize = 11.sp,
                        color = colors.onSurfaceVariantSummary,
                    )
                    CloudField(
                        label = "可选：覆盖「身份与运行环境」段（≤8000 字；留空用内置；输出格式/工具/安全段始终追加）",
                        value = override,
                        onValueChange = { override = it },
                        placeholder = "留空使用内置环境说明",
                        singleLine = false,
                        minHeight = 64,
                    )
                    Text(
                        text = preview,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = colors.onSurfaceVariantSummary,
                    )
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TextButton(text = if (busy) "测试中…" else "保存配置", onClick = { onSave() })
                TextButton(text = "测试连接", onClick = { onTest() })
            }
            CloudNote(note, isError = noteIsError)
            Text(
                text = "提示：保存配置不会发请求；只有「测试连接」或云端模式下对话且已同意隐私说明时才发送。" +
                    "“测试连接”只发一条 ping（system: Connectivity test / user: ping），超时取 min(配置超时, 15 秒)。",
                fontSize = 11.sp,
                color = colors.onSurfaceVariantSummary,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }
    }

    if (showPrivacy) {
        Dialog(onDismissRequest = { showPrivacy = false }) {
            Card(insideMargin = PaddingValues(20.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(text = "同意云端对话隐私说明？", fontSize = 16.sp, fontWeight = FontWeight.Medium)
                    Text(
                        text = engine.privacyMessageFor(baseUrl, model),
                        fontSize = 13.sp,
                        color = colors.onSurfaceVariantSummary,
                    )
                    Text(
                        text = "同意后，对话才会发送到上述端点；更换 Base URL 需要重新确认。可随时撤销同意、清除 Key 或切回本地模式。",
                        fontSize = 12.sp,
                        color = colors.onSurfaceVariantSummary,
                    )
                    Text(
                        text = "发送目的地：${baseUrl.trim().trimEnd('/')}（模型：${model.trim().ifEmpty { "未配置" }}）",
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                        color = colors.onSurfaceVariantSummary,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(
                            text = "取消",
                            onClick = {
                                showPrivacy = false
                                notify("未同意隐私说明：不会发送云端请求")
                            },
                        )
                        TextButton(
                            text = "同意并继续",
                            onClick = {
                                engine.acceptPrivacy()
                                showPrivacy = false
                                refresh()
                                notify("已同意隐私说明（已保存）")
                            },
                        )
                    }
                }
            }
        }
    }
}
