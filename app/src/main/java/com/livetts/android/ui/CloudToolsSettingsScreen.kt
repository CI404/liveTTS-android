package com.livetts.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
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
import com.livetts.android.core.cloud.CLOUD_TOOL_IDS
import com.livetts.android.core.cloud.CLOUD_TOOL_SPECS
import com.livetts.android.core.cloud.CloudTools
import com.livetts.android.core.cloud.InferenceMode
import com.livetts.android.core.cloud.SOURCE_PREF_AUTO
import com.livetts.android.core.cloud.SOURCE_PREF_DOMESTIC
import com.livetts.android.core.cloud.SOURCE_PREF_OVERSEAS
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

private const val CLOUD_TOOLS_PRIVACY_MESSAGE =
    "开启后，联网工具会按系统区域/语言/时区（本地信息，不使用定位、不做 IP 定位）自动优先选择数据源：" +
        "国内优先「和风天气 QWeather / 高德地图」（需你在设置里填写自备 Key）；自动模式下国内源未配置、" +
        "请求失败或超时会回落到境外服务（Open-Meteo、OpenStreetMap Nominatim、维基百科 Wikipedia、" +
        "Frankfurter），并在结果中标注「数据来源=海外」。问天气会发送城市名，问百科会发送查询词，" +
        "问汇率会发送货币代码。可设为「仅国内」禁止一切境外请求，或随时关闭总开关。"

/**
 * 「联网智能（工具）」设置页（对齐 CLOUD_TOOLS.md §7 / 鸿蒙 CloudToolsSettings）。
 * 总开关（首次弹隐私说明）→ 地区与数据源偏好 → 我的城市 → 和风/高德自备 Key → 海外源说明 → 6 个工具开关 → 隐私说明。
 * 修改立即落盘；当前是本地模式时页面明确说明不生效、不发任何网络请求。
 */
@Composable
fun CloudToolsSettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val colors = MiuixTheme.colorScheme

    var conf by remember { mutableStateOf(CloudTools.currentConfig()) }
    var regionLabel by remember { mutableStateOf(CloudTools.regionLabel()) }
    var mode by remember { mutableStateOf(InferenceMode.current(context)) }
    var city by remember { mutableStateOf(conf.city) }
    var qHost by remember { mutableStateOf(conf.qweatherHost) }
    var qKey by remember { mutableStateOf("") }
    var aKey by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    var noteError by remember { mutableStateOf(false) }
    var showPrivacy by remember { mutableStateOf(false) }

    fun refresh() {
        conf = CloudTools.currentConfig()
        regionLabel = CloudTools.regionLabel()
        mode = InferenceMode.current(context)
        city = conf.city
        qHost = conf.qweatherHost
    }

    fun notify(text: String, error: Boolean = false) {
        note = text
        noteError = error
    }

    fun onToggleMaster(on: Boolean) {
        if (on && !conf.privacyAccepted) {
            showPrivacy = true
            return
        }
        CloudTools.setEnabled(on)
        refresh()
        notify(if (on) "已开启联网智能（需联网模式才会执行工具）" else "已关闭联网智能：不会再执行任何联网工具")
    }

    fun prefLabel(p: String): String = when (p) {
        SOURCE_PREF_DOMESTIC -> "仅国内"
        SOURCE_PREF_OVERSEAS -> "仅海外"
        else -> "自动（按地区）"
    }

    Scaffold(
        topBar = {
            SmallTopAppBar(
                title = "联网智能",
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
            SmallTitle("当前模式")
            Card(insideMargin = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = if (mode == InferenceMode.CLOUD) "联网模式：联网工具可生效（还需开启总开关与对应工具）"
                        else "本地模式：联网工具不生效、不发起任何网络请求",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = "模式在「设置 → 云端对话」里切换（本地 / 云端）。这里只配置联网工具；" +
                            "当前模式为本地时仍可预先保存配置。",
                        fontSize = 11.sp,
                        color = colors.onSurfaceVariantSummary,
                    )
                }
            }

            SmallTitle("总开关")
            Card {
                BasicComponent(
                    title = "联网智能",
                    summary = if (conf.privacyAccepted) {
                        if (conf.enabled) "已开启并同意隐私说明：命中的工具才会执行" else "已同意隐私说明，当前关闭"
                    } else {
                        "未开启（首次开启会先弹出隐私说明）"
                    },
                    endActions = {
                        Switch(checked = conf.enabled, onCheckedChange = { on -> onToggleMaster(on) })
                    },
                )
            }

            SmallTitle("自动检测到的地区")
            Card(insideMargin = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(text = regionLabel, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                    Text(
                        text = "只用系统区域 / 语言 / 时区（本地信息）判定一次：系统区域 → 系统语言 → 系统时区 → 默认国内；" +
                            "不申请定位权限、不调用定位、不做 IP 定位或联网查询归属地。换地区/语言后下次启动会重新判定。",
                        fontSize = 11.sp,
                        color = colors.onSurfaceVariantSummary,
                    )
                }
            }

            SmallTitle("数据源偏好")
            Card(insideMargin = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(text = "当前：${prefLabel(conf.sourcePref)}", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(
                            text = if (conf.sourcePref == SOURCE_PREF_AUTO) "自动（当前）" else "自动",
                            onClick = {
                                CloudTools.setSourcePref(SOURCE_PREF_AUTO)
                                refresh()
                                notify("数据源偏好：自动（按地区）")
                            },
                        )
                        TextButton(
                            text = if (conf.sourcePref == SOURCE_PREF_DOMESTIC) "仅国内（当前）" else "仅国内",
                            onClick = {
                                CloudTools.setSourcePref(SOURCE_PREF_DOMESTIC)
                                refresh()
                                notify("数据源偏好：仅国内（绝不请求境外服务；wiki/fx 不可用）")
                            },
                        )
                        TextButton(
                            text = if (conf.sourcePref == SOURCE_PREF_OVERSEAS) "仅海外（当前）" else "仅海外",
                            onClick = {
                                CloudTools.setSourcePref(SOURCE_PREF_OVERSEAS)
                                refresh()
                                notify("数据源偏好：仅海外")
                            },
                        )
                    }
                    Text(
                        text = "自动：国内地区优先已配置的国内天气源（和风 → 高德），无 Key/失败/超时回落 Open-Meteo；" +
                            "海外地区优先 Open-Meteo，失败可回落已配置的国内源。wiki/fx 国内暂无可靠免费源，自动模式走海外并标注来源。\n" +
                            "仅国内：只允许和风/高德；wiki/fx 明确不可用，绝不发境外请求。仅海外：只用 Open-Meteo / Wikipedia / Frankfurter。\n" +
                            "时间、算式、单位换算为本机计算，不受数据源偏好影响。",
                        fontSize = 11.sp,
                        color = colors.onSurfaceVariantSummary,
                    )
                }
            }

            SmallTitle("我的城市")
            Card(insideMargin = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    CloudField(
                        label = "城市名（1–40 字符；句子里临时指定的城市优先）",
                        value = city,
                        onValueChange = { city = it },
                        placeholder = "例如 北京 / 东京 / Tokyo",
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(
                            text = "保存我的城市",
                            onClick = {
                                val err = CloudTools.setCity(city)
                                if (err.isEmpty()) {
                                    refresh()
                                    notify(if (conf.city.isEmpty()) "已清除我的城市" else "已保存我的城市")
                                } else {
                                    notify(err, error = true)
                                }
                            },
                        )
                        TextButton(
                            text = "清空",
                            onClick = {
                                CloudTools.clearCity()
                                refresh()
                                notify("已清除我的城市")
                            },
                        )
                    }
                }
            }

            SmallTitle("和风天气 QWeather（国内主源）")
            Card(insideMargin = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "在 console.qweather.com 查看 API Host 并创建 API Key（只接受 *.qweatherapi.com；" +
                            "Key 只通过 X-QW-Api-Key 请求头发送）。免费额度与认证要求以官网为准。" +
                            (if (conf.qweatherKey.isNotEmpty()) " 当前 Key：已保存（不回显）" else " 当前 Key：未保存"),
                        fontSize = 11.sp,
                        color = colors.onSurfaceVariantSummary,
                    )
                    CloudField(
                        label = "API Host（形如 xxxx.qweatherapi.com）",
                        value = qHost,
                        onValueChange = { qHost = it },
                        placeholder = "xxxx.qweatherapi.com",
                        monospace = true,
                    )
                    CloudField(
                        label = "API Key（密码框；留空保持不变）",
                        value = qKey,
                        onValueChange = { qKey = it },
                        placeholder = if (conf.qweatherKey.isNotEmpty()) "已保存，留空不改" else "输入和风 API Key",
                        password = true,
                        monospace = true,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(
                            text = "保存和风配置",
                            onClick = {
                                val err = CloudTools.setQweatherConfig(qHost, qKey)
                                if (err.isEmpty()) {
                                    qKey = ""
                                    refresh()
                                    notify("和风天气配置已保存")
                                } else {
                                    notify(err, error = true)
                                }
                            },
                        )
                        TextButton(
                            text = "清除和风配置",
                            onClick = {
                                CloudTools.clearQweather()
                                qHost = ""
                                qKey = ""
                                refresh()
                                notify("已清除和风天气 Host 与 Key")
                            },
                        )
                    }
                }
            }

            SmallTitle("高德地图（国内备源）")
            Card(insideMargin = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "在 lbs.amap.com 创建 Web 服务 API Key（个人认证后天气/地理编码额度以控制台为准；" +
                            "高德天气不提供降水概率）。" +
                            (if (conf.amapKey.isNotEmpty()) " 当前 Key：已保存（不回显）" else " 当前 Key：未保存"),
                        fontSize = 11.sp,
                        color = colors.onSurfaceVariantSummary,
                    )
                    CloudField(
                        label = "高德 Web 服务 Key（密码框）",
                        value = aKey,
                        onValueChange = { aKey = it },
                        placeholder = if (conf.amapKey.isNotEmpty()) "已保存，留空不改" else "输入高德 Key",
                        password = true,
                        monospace = true,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(
                            text = "保存高德 Key",
                            onClick = {
                                val err = CloudTools.setAmapKey(aKey)
                                if (err.isEmpty()) {
                                    aKey = ""
                                    refresh()
                                    notify("高德 Key 已保存")
                                } else {
                                    notify(err, error = true)
                                }
                            },
                        )
                        TextButton(
                            text = "清除高德 Key",
                            onClick = {
                                CloudTools.clearAmap()
                                aKey = ""
                                refresh()
                                notify("已清除高德 Key")
                            },
                        )
                    }
                }
            }

            SmallTitle("海外源（兜底 / 仅海外，无需 Key）")
            Card(insideMargin = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("· Open-Meteo（天气，geocoding + forecast；CC BY 4.0）", fontSize = 12.sp)
                    Text("· OpenStreetMap Nominatim（仅当 Open-Meteo 找不到中文城市名/只匹配到无人口小地名时兜底一次；© OpenStreetMap contributors，ODbL；进程内单城市缓存 7 天）", fontSize = 11.sp, color = colors.onSurfaceVariantSummary)
                    Text("· Wikipedia REST API（百科摘要 zh/ja/en；CC BY-SA 4.0；带可识别 User-Agent）", fontSize = 12.sp)
                    Text("· Frankfurter（汇率，欧洲央行参考汇率，非交易价；只发货币代码，不发送金额）", fontSize = 12.sp)
                    Text(
                        text = "仅国内模式下不会请求以上任何境外服务；自动模式下国内源未配置/失败/超时的回落会在结果里标明「数据来源=海外」。",
                        fontSize = 11.sp,
                        color = colors.onSurfaceVariantSummary,
                    )
                }
            }

            SmallTitle("工具列表")
            Card(insideMargin = PaddingValues(horizontal = 16.dp, vertical = 6.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    val specsById = CLOUD_TOOL_SPECS.associateBy { it.id }
                    for (id in CLOUD_TOOL_IDS) {
                        val spec = specsById[id] ?: continue
                        BasicComponent(
                            title = "${spec.label} · ${if (spec.network) "联网" else "本机"}",
                            summary = "${spec.provider}\n${spec.desc}\n发送：${spec.sends}",
                            endActions = {
                                Switch(
                                    checked = CloudTools.isToolConfigured(id),
                                    onCheckedChange = { on ->
                                        CloudTools.setToolEnabled(id, on)
                                        refresh()
                                        notify("${spec.label}：" + if (on) "已开启" else "已关闭")
                                    },
                                )
                            },
                        )
                    }
                }
            }

            SmallTitle("数据与隐私")
            Card(insideMargin = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "配置保存在本机 files/cloud_tools.json（enabled / privacyAccepted / city / disabled / sourcePref / " +
                            "qweatherHost / qweatherKey / amapKey）。和风/高德 Key 为自备 Key，只存在本机沙箱，不回显、不写日志、" +
                            "不进 LLM 消息，只发送给对应服务商（和风请求头 / 高德查询参数）。",
                        fontSize = 11.sp,
                        color = colors.onSurfaceVariantSummary,
                    )
                    Text(
                        text = "涉及数据出境：自动模式下国内源未配置/失败/超时会向境外服务发送城市名或货币代码等（结果标明来源）；" +
                            "设为「仅国内」可避免一切境外请求。日志只记 tool/source/provider/ok/毫秒/错误码，" +
                            "不记录城市名、查询词、Key 或完整 URL。",
                        fontSize = 11.sp,
                        color = colors.onSurfaceVariantSummary,
                    )
                }
            }

            CloudNote(note, isError = noteError)
            Text(
                text = "提醒：工具结果只作为事实参考回传给云端模型；失败时不编造，会明确说明查询不到。",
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
                    Text(text = "开启联网智能？", fontSize = 16.sp, fontWeight = FontWeight.Medium)
                    Text(
                        text = CLOUD_TOOLS_PRIVACY_MESSAGE,
                        fontSize = 13.sp,
                        color = colors.onSurfaceVariantSummary,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(
                            text = "取消",
                            onClick = {
                                showPrivacy = false
                                notify("未同意隐私说明：联网智能保持关闭")
                            },
                        )
                        TextButton(
                            text = "同意并开启",
                            onClick = {
                                CloudTools.acceptPrivacyAndEnable()
                                showPrivacy = false
                                refresh()
                                notify("已同意隐私说明并开启联网智能")
                            },
                        )
                    }
                }
            }
        }
    }
}
