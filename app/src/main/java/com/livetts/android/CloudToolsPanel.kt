package com.livetts.android

import android.util.Log
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.livetts.android.core.CloudToolChatResult
import com.livetts.android.core.CloudTools
import com.livetts.android.space.Confirm
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
private fun ToolsField(
    label: String,
    value: String,
    secret: Boolean = false,
    change: (String) -> Unit,
) {
    val c = MiuixTheme.colorScheme
    OutlinedTextField(
        value, change, Modifier.fillMaxWidth(),
        label = { Text(label, fontSize = 13.sp) },
        keyboardOptions = if (secret) KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false) else KeyboardOptions.Default,
        singleLine = true,
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
        colors = OutlinedTextFieldDefaults.colors(
            focusedTextColor = c.onSurface, unfocusedTextColor = c.onSurface,
            focusedBorderColor = c.primary, unfocusedBorderColor = c.onSurfaceVariantSummary, cursorColor = c.primary,
            focusedLabelColor = c.primary, unfocusedLabelColor = c.onSurfaceSecondary,
        ),
    )
}

/**
 * 联网智能设置面板（DS-12，对齐鸿蒙 `pages/CloudToolsSettings.ets` + `services/CloudTools.ets`）。
 *
 * 入口：SettingsScreen「陪伴」页 `CompanionPanel()` 附近调用 `CloudToolsPanel()`（DS-13 接线）。
 * - 总开关：默认关闭；开启前必须同意隐私说明（版本化专项 consent：`CloudTools.CONSENT_VERSION`），
 *   并且要求全局 [PrivacyConsent.isAgreed] 为真（fail-closed，未同意全局隐私时 CloudTools 不生效）。
 * - 6 个工具单开关（weather / time / wiki / fx / calc / unit）、数据源偏好（自动/仅国内/仅海外）、
 *   工具调用模式（auto/prompt/off）、我的城市、国内源自备 Key（和风 Host+Key / 高德 Key，不回显已存 Key）。
 * - 预览测试：按当前设置执行一句查询（时间/计算/单位换算不联网；天气/百科/汇率会按来源偏好访问白名单网络）。
 * - 所有读盘/写盘/网络都在 Dispatchers.IO；所有文字显式用 MiuixTheme 颜色（无默认黑字），长文本自动换行。
 * - 密钥只进输入框状态与 `noBackupFilesDir/cloud_tools.json`，不进日志、不回显。
 */
@Composable
internal fun CloudToolsPanel() {
    val ctx = LocalContext.current.applicationContext
    val c = MiuixTheme.colorScheme
    val scope = rememberCoroutineScope()

    var tick by remember { mutableIntStateOf(0) }
    var ready by remember { mutableStateOf(false) }
    var expanded by remember { mutableStateOf(false) }
    var showPrivacy by remember { mutableStateOf(false) }
    var globalAgreed by remember { mutableStateOf(true) }
    var notice by remember { mutableStateOf("") }
    var noticeError by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }

    var cityInput by remember { mutableStateOf("") }
    var query by remember { mutableStateOf("") }
    var previewBusy by remember { mutableStateOf(false) }
    var previewResult by remember { mutableStateOf<CloudToolChatResult?>(null) }
    var previewNote by remember { mutableStateOf("") }

    var showKeys by remember { mutableStateOf(false) }
    var qHost by remember { mutableStateOf("") }
    var qKey by remember { mutableStateOf("") }
    var amapKey by remember { mutableStateOf("") }

    suspend fun reload() {
        globalAgreed = withContext(Dispatchers.IO) {
            runCatching { PrivacyConsent.isAgreed(ctx) }.getOrDefault(false)
        }
        cityInput = CloudTools.myCity()
        tick++
    }

    fun act(label: String, errorIsNotice: Boolean = true, block: suspend () -> String) {
        if (busy) return
        busy = true
        notice = label
        noticeError = false
        scope.launch {
            var msg = "操作失败，请稍后重试"
            var ok = false
            try {
                msg = withContext(Dispatchers.IO) { block() }
                ok = msg.isEmpty()
            } catch (e: Exception) {
                msg = "操作失败，请稍后重试"
                ok = false
            }
            reload()
            notice = if (msg.isEmpty()) label else msg
            noticeError = !ok && errorIsNotice
            busy = false
        }
    }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            runCatching { CloudTools.init(ctx) }
            // 只记录脱敏诊断（tool/source/provider/ok/ms/err 码；不含城市/查询词/算式/Key）
            CloudTools.setLogSink { line -> runCatching { Log.i("CloudTools", line) } }
        }
        ready = true
        reload()
    }

    val enabled = remember(tick, ready) { CloudTools.isEnabled() }
    val accepted = remember(tick, ready) { CloudTools.isPrivacyAccepted() }
    val pref = remember(tick, ready) { CloudTools.sourcePref() }
    val mode = remember(tick, ready) { CloudTools.toolMode() }
    val specs = remember { CloudTools.toolSpecs() }

    val summary = when {
        !ready -> "正在读取联网智能设置…"
        enabled -> "已开启 · " + CloudTools.sourcePrefLabel() + " · 工具调用：" + CloudTools.toolModeLabel()
        accepted -> "已同意隐私说明，但总开关关闭（或全局隐私未同意）"
        else -> "默认关闭。开启前需同意隐私说明；时间/算式/单位换算在本机完成，天气/百科/汇率会访问第三方数据源"
    }

    SmallTitle("联网智能")
    Card(insideMargin = PaddingValues(14.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            BasicComponent(
                title = "联网智能（天气 / 时间 / 百科 / 汇率 / 计算 / 单位） · " + if (enabled) "已开启" else "已关闭",
                summary = summary,
                endActions = {
                    Switch(
                        checked = enabled,
                        onCheckedChange = { on ->
                            if (busy) return@Switch
                            if (!on) {
                                act("已关闭联网智能") {
                                    CloudTools.setEnabled(false)
                                    ""
                                }
                            } else if (!globalAgreed) {
                                notice = "请先在设置「隐私与协议」中同意隐私政策；未同意全局隐私时联网智能不会生效。"
                                noticeError = true
                            } else if (!accepted) {
                                showPrivacy = true
                            } else {
                                act("已开启联网智能") {
                                    if (!CloudTools.setEnabled(true)) "已开启，但写入设置失败（重启后会丢失）" else ""
                                }
                            }
                        },
                    )
                },
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(
                    text = if (expanded) "收起联网智能设置" else "展开联网智能设置",
                    onClick = { expanded = !expanded; if (expanded) scope.launch { reload() } },
                )
                Text(
                    if (enabled) "● 生效中" else "○ 未生效",
                    fontSize = 12.sp,
                    color = if (enabled) c.primary else c.onSurfaceSecondary,
                )
            }
            if (notice.isNotBlank()) {
                Text(notice, fontSize = 13.sp, color = if (noticeError) c.error else c.primary)
            }
            if (!globalAgreed) {
                Text(
                    "尚未同意全局隐私政策（隐私与协议）：联网智能在全局同意前不会发起任何查询；请先到「隐私与协议」同意。",
                    fontSize = 12.sp, color = c.error,
                )
            }
            if (!expanded) {
                Text(
                    "开启后：问天气发送城市名、问百科发送查询词、问汇率发送货币代码；时间、算式、单位换算在本机完成。",
                    fontSize = 12.sp, color = c.onSurfaceSecondary,
                )
            } else {
                // ---------------- 隐私说明与专项同意 ----------------
                Text("隐私说明与同意", fontSize = 15.sp, color = c.onSurface)
                Text(
                    CloudTools.PRIVACY_MESSAGE,
                    fontSize = 12.sp, color = c.onSurfaceSecondary,
                )
                Text(
                    "联网工具专项同意：${if (accepted) "已同意（版本 ${CloudTools.CONSENT_VERSION}）" else "未同意"}",
                    fontSize = 13.sp, color = if (accepted) c.primary else c.onSurface,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (!accepted) {
                        TextButton(text = "查看隐私说明并同意", onClick = { showPrivacy = true })
                    } else {
                        TextButton(text = "撤回联网工具同意并关闭", onClick = {
                            act("已撤回联网工具同意") {
                                CloudTools.revokePrivacy()
                                ""
                            }
                        })
                    }
                }
                HorizontalDivider()

                // ---------------- 数据源偏好 ----------------
                Text("数据源偏好", fontSize = 15.sp, color = c.onSurface)
                Text("地区判定（只用系统区域/语言/时区，不定位）：" + CloudTools.regionLabel(), fontSize = 12.sp, color = c.onSurfaceSecondary)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    listOf(
                        CloudTools.SOURCE_PREF_AUTO to "自动（按地区）",
                        CloudTools.SOURCE_PREF_DOMESTIC to "仅国内",
                        CloudTools.SOURCE_PREF_OVERSEAS to "仅海外",
                    ).forEach { (value, label) ->
                        TextButton(
                            text = (if (pref == value) "● " else "○ ") + label,
                            onClick = {
                                act("数据源偏好已设为「$label」") {
                                    if (!CloudTools.setSourcePref(value)) "已设置，但写入设置失败（重启后会丢失）" else ""
                                }
                            },
                        )
                    }
                }
                Text(
                    when (pref) {
                        CloudTools.SOURCE_PREF_DOMESTIC -> "仅国内：只访问和风/高德（需自备 Key）；天气无可用源时报错，百科/汇率明确不可用，绝不发境外请求。"
                        CloudTools.SOURCE_PREF_OVERSEAS -> "仅海外：天气用 Open-Meteo（+ OSM Nominatim）；百科 Wikipedia；汇率 Frankfurter。"
                        else -> "自动：国内地区优先和风/高德（已配置时），失败或未配置回落 Open-Meteo 等海外源，并在结果标明「数据来源=海外」。"
                    },
                    fontSize = 12.sp, color = c.onSurfaceSecondary,
                )
                HorizontalDivider()

                // ---------------- 我的城市 ----------------
                Text("我的城市（问天气未指定城市时使用）", fontSize = 15.sp, color = c.onSurface)
                ToolsField("城市名，例如 北京 / 东京 / Tokyo（最多 ${CloudTools.CITY_MAX_LEN} 字）", cityInput) { cityInput = it.take(80) }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(text = "保存城市", onClick = {
                        act("已保存我的城市") {
                            CloudTools.setCity(cityInput)
                        }
                    })
                }
                HorizontalDivider()

                // ---------------- 单工具开关 ----------------
                Text("工具开关（关闭的工具不会发给云端模型，也不会被执行）", fontSize = 15.sp, color = c.onSurface)
                specs.forEach { spec ->
                    val on = CloudTools.isToolConfigured(spec.id)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(spec.label + " · " + (if (spec.network) "联网" else "本机"), fontSize = 14.sp, color = c.onSurface)
                            Text(spec.desc, fontSize = 12.sp, color = c.onSurfaceSecondary)
                            Text("提供方：" + spec.provider, fontSize = 12.sp, color = c.onSurfaceSecondary)
                            Text("发送内容：" + spec.sends, fontSize = 12.sp, color = c.onSurfaceVariantSummary)
                        }
                        Switch(
                            checked = on,
                            onCheckedChange = { next ->
                                act((if (next) "已开启" else "已关闭") + "「" + spec.label + "」") {
                                    if (!CloudTools.setToolEnabled(spec.id, next)) "已设置，但写入设置失败（重启后会丢失）" else ""
                                }
                            },
                        )
                    }
                    HorizontalDivider()
                }

                // ---------------- 工具调用模式 ----------------
                Text("云端模型工具调用模式", fontSize = 15.sp, color = c.onSurface)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    listOf(
                        CloudTools.TOOL_MODE_AUTO to "自动",
                        CloudTools.TOOL_MODE_PROMPT to "仅提示词注入",
                        CloudTools.TOOL_MODE_OFF to "关闭",
                    ).forEach { (value, label) ->
                        TextButton(
                            text = (if (mode == value) "● " else "○ ") + label,
                            onClick = {
                                act("工具调用模式已设为「$label」") {
                                    if (!CloudTools.setToolMode(value)) "已设置，但写入设置失败（重启后会丢失）" else ""
                                }
                            },
                        )
                    }
                }
                Text(
                    "当前：" + CloudTools.toolModeLabel() + "。自动 = 请求携带 OpenAI tools（function calling），最多 2 轮工具、单轮最多 6 个调用；" +
                        "端点不支持 tools 时自动降级为提示词注入重试一次。",
                    fontSize = 12.sp, color = c.onSurfaceSecondary,
                )
                HorizontalDivider()

                // ---------------- 预览 / 测试 ----------------
                Text("工具预览 / 测试", fontSize = 15.sp, color = c.onSurface)
                Text(
                    "按当前设置执行一句查询并显示结果（真实调用当前数据源；时间/计算/单位换算不联网）。" +
                        "未开启或未同意隐私时不会执行任何查询。",
                    fontSize = 12.sp, color = c.onSurfaceSecondary,
                )
                ToolsField("例如：现在几点 / 计算 (12+8)/4 / 100 公里等于多少英里 / 今天北京天气", query) { query = it.take(200) }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(text = if (previewBusy) "查询中…" else "测试查询", onClick = {
                        if (previewBusy) return@TextButton
                        val q = query.trim()
                        if (q.isEmpty()) {
                            previewNote = "请先输入一句查询"
                            previewResult = null
                            return@TextButton
                        }
                        previewBusy = true
                        previewNote = ""
                        previewResult = null
                        scope.launch {
                            val r = withContext(Dispatchers.IO) {
                                runCatching { CloudTools.handleChat(q) }.getOrNull()
                            }
                            previewBusy = false
                            previewResult = r
                            previewNote = if (r == null) {
                                if (!CloudTools.isEnabled()) "联网智能未开启或未同意隐私说明，未执行查询。"
                                else "未命中任何已启用的工具（或该工具已关闭）。"
                            } else ""
                        }
                    })
                }
                if (previewNote.isNotBlank()) Text(previewNote, fontSize = 13.sp, color = c.onSurfaceSecondary)
                previewResult?.let { r ->
                    Text(r.zh, fontSize = 14.sp, color = c.onSurface)
                    Text(
                        if (r.ok) "来源：" + r.source + " · " + r.latencyMs + "ms"
                        else "错误：" + CloudTools.errorLabel(r.error) + "（" + r.error + "）",
                        fontSize = 12.sp,
                        color = if (r.ok) c.primary else c.error,
                    )
                    if (r.ok) {
                        Text("给模型的事实摘要：\n" + r.summary, fontSize = 12.sp, color = c.onSurfaceSecondary)
                    }
                }
                HorizontalDivider()

                // ---------------- 国内数据源 Key（可选） ----------------
                Text("国内数据源 Key（可选，仅和风天气 / 高德地图）", fontSize = 15.sp, color = c.onSurface)
                Text(
                    "和风天气：" + (if (CloudTools.qweatherConfigured()) "已配置（Host + Key）" else "未配置") +
                        " · 高德地图：" + (if (CloudTools.amapConfigured()) "已配置 Key" else "未配置") +
                        "。不配置时自动模式使用海外 Open-Meteo。",
                    fontSize = 12.sp, color = c.onSurfaceSecondary,
                )
                TextButton(text = if (showKeys) "收起 Key 配置" else "展开 Key 配置", onClick = { showKeys = !showKeys })
                if (showKeys) {
                    Text(
                        "已保存的 Key 不会回显，只保存在本机沙箱（noBackupFilesDir/cloud_tools.json），不写日志；" +
                            "和风 Key 只发往 *.qweatherapi.com，高德 Key 只发往 restapi.amap.com。",
                        fontSize = 12.sp, color = c.onSurfaceSecondary,
                    )
                    ToolsField("和风天气 API Host（xxxx.qweatherapi.com，不带 https://）", qHost) { qHost = it.take(120) }
                    ToolsField("和风天气 API Key（留空表示沿用已保存 Key）", qKey, secret = true) { qKey = it.take(200) }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(text = "保存和风配置", onClick = {
                            act("已保存和风天气配置") {
                                val err = CloudTools.setQweatherConfig(qHost, qKey)
                                if (err.isEmpty()) {
                                    qKey = ""
                                    qHost = ""
                                }
                                err
                            }
                        })
                        TextButton(text = "清除和风配置", onClick = {
                            act("已清除和风天气配置") {
                                qKey = ""
                                qHost = ""
                                if (!CloudTools.clearQweather()) "已清除，但写入设置失败（重启后会丢失）" else ""
                            }
                        })
                    }
                    ToolsField("高德地图 Web 服务 Key（留空不变）", amapKey, secret = true) { amapKey = it.take(200) }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(text = "保存高德 Key", onClick = {
                            act("已保存高德 Key") {
                                val err = CloudTools.setAmapKey(amapKey)
                                if (err.isEmpty()) amapKey = ""
                                err
                            }
                        })
                        TextButton(text = "清除高德 Key", onClick = {
                            act("已清除高德 Key") {
                                amapKey = ""
                                if (!CloudTools.clearAmap()) "已清除，但写入设置失败（重启后会丢失）" else ""
                            }
                        })
                    }
                }
            }
        }
    }

    if (showPrivacy) {
        Confirm(
            title = CloudTools.PRIVACY_TITLE,
            info = CloudTools.PRIVACY_MESSAGE + "\n\n（隐私说明版本 ${CloudTools.CONSENT_VERSION}；全局隐私政策请先在「隐私与协议」中同意。）",
            no = { showPrivacy = false },
        ) {
            showPrivacy = false
            if (!globalAgreed) {
                notice = "请先在设置「隐私与协议」中同意隐私政策；未同意全局隐私时联网智能不会生效。"
                noticeError = true
            } else {
                act("已同意隐私说明并开启联网智能") {
                    if (CloudTools.acceptPrivacyAndEnable()) "" else "已同意并开启，但写入设置失败（重启后会丢失）"
                }
            }
        }
    }
}
