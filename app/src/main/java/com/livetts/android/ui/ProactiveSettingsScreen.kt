package com.livetts.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.background
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.livetts.android.core.proactive.FREQ_HIGH
import com.livetts.android.core.proactive.FREQ_LOW
import com.livetts.android.core.proactive.FREQ_MEDIUM
import com.livetts.android.core.proactive.ProactiveController
import com.livetts.android.core.proactive.ProactiveRules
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
 * 「主动关怀」设置页（三级页，从 设置 → 提醒 → 主动关怀 进入）。
 *
 * 对齐鸿蒙 `pages/ProactiveSettings.ets` 与 docs/ASSISTANT_PROACTIVE.md §3（Android 简化版）：
 *  - 主动问候开关 + 今日已问候的时段数（N/4）+「重置今日记录」；
 *  - 安静时段两个 HH:MM 输入框 + 保存（走 `ProactiveController.setQuietHours`，失败原样显示错误）；
 *  - 随机小事件开关 + 频率三选一（低/中/高 → `setEventFrequency`，显示冷却/概率/上限）；
 *  - 天气 / 云端 LLM 润色：Android 端暂无联网天气、默认不调用云端 LLM → 页面只如实说明；
 *  - 数据与隐私说明。
 *
 * 所有改动立即写回 `proactive.json` 并持久化，下一次 tick 生效（无需重启）。
 */
@Composable
fun ProactiveSettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val colors = MiuixTheme.colorScheme
    if (!ProactiveController.isInitialized()) ProactiveController.init(context.filesDir)

    var cfg by remember { mutableStateOf(ProactiveController.getConfig()) }
    var greetedCount by remember { mutableStateOf(ProactiveController.greetedTodayCount()) }
    var quietStart by remember { mutableStateOf(cfg.quietStart) }
    var quietEnd by remember { mutableStateOf(cfg.quietEnd) }
    var message by remember { mutableStateOf<String?>(null) }

    fun refresh() {
        cfg = ProactiveController.getConfig()
        greetedCount = ProactiveController.greetedTodayCount()
    }

    Scaffold(
        topBar = {
            SmallTopAppBar(
                title = "主动关怀",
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
            Box(modifier = Modifier.fillMaxWidth().height(20.dp)) {
                message?.let {
                    Text(text = it, fontSize = 13.sp, color = colors.primary)
                }
            }

            // ---------------- 主动问候 ----------------
            SmallTitle("主动问候")
            Card {
                BasicComponent(
                    title = "主动问候",
                    summary = "早上/中午/晚上/深夜每个时段每天最多一次；关掉后不再气泡或朗读",
                    endActions = {
                        Switch(
                            checked = cfg.greetingEnabled,
                            onCheckedChange = { on ->
                                ProactiveController.setGreetingEnabled(on)
                                refresh()
                                message = if (on) "已开启主动问候" else "已关闭主动问候：安静时段外也不会主动开口"
                            },
                        )
                    },
                )
                Column(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = "今日已问候：${greetedCount}/4 个时段",
                        fontSize = 13.sp,
                        color = colors.onSurfaceVariantSummary,
                    )
                    TextButton(
                        text = "重置今日记录（便于重试/测试）",
                        onClick = {
                            ProactiveController.clearTodayGreetings()
                            refresh()
                            message = "已清掉今天的问候去重记录（不动历史）"
                        },
                        minWidth = 0.dp,
                        minHeight = 32.dp,
                        insideMargin = PaddingValues(horizontal = 12.dp, vertical = 2.dp),
                    )
                }
            }

            // ---------------- 安静时段 ----------------
            SmallTitle("安静时段")
            Card(insideMargin = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "安静时段内不问候、也不触发随机小事件。默认 23:30–07:30，" +
                            "支持跨午夜；起止不能相同（相同视为未启用）。",
                        fontSize = 12.sp,
                        color = colors.onSurfaceVariantSummary,
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        QuietField(
                            label = "开始",
                            value = quietStart,
                            modifier = Modifier.weight(1f),
                            onValueChange = { quietStart = it },
                        )
                        QuietField(
                            label = "结束",
                            value = quietEnd,
                            modifier = Modifier.weight(1f),
                            onValueChange = { quietEnd = it },
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(
                            text = "保存安静时段",
                            onClick = {
                                val err = ProactiveController.setQuietHours(quietStart, quietEnd)
                                if (err.isEmpty()) {
                                    refresh()
                                    quietStart = cfg.quietStart
                                    quietEnd = cfg.quietEnd
                                    message = "已保存安静时段：${cfg.quietStart}–${cfg.quietEnd}"
                                } else {
                                    message = err
                                }
                            },
                        )
                        TextButton(
                            text = "恢复默认 23:30–07:30",
                            onClick = {
                                val err = ProactiveController.setQuietHours("23:30", "07:30")
                                if (err.isEmpty()) {
                                    refresh()
                                    quietStart = cfg.quietStart
                                    quietEnd = cfg.quietEnd
                                    message = "已恢复默认安静时段"
                                } else {
                                    message = err
                                }
                            },
                        )
                    }
                    Text(
                        text = "当前生效：${cfg.quietStart}–${cfg.quietEnd}（HH:MM 半开区间，开始含、结束不含）",
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = colors.onSurfaceVariantSummary,
                    )
                }
            }

            // ---------------- 随机小事件 ----------------
            SmallTitle("随机小事件")
            Card {
                BasicComponent(
                    title = "随机小事件",
                    summary = "只在前台定时器里按概率/冷却检查；喝水、活动肩膀、深呼吸等（共 11 条）",
                    endActions = {
                        Switch(
                            checked = cfg.eventEnabled,
                            onCheckedChange = { on ->
                                ProactiveController.setEventEnabled(on)
                                refresh()
                                message = if (on) "已开启随机小事件" else "已关闭随机小事件"
                            },
                        )
                    },
                )
                Column(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = "频率档位：" + ProactiveRules.frequencyLabel(cfg.eventFrequency),
                        fontSize = 12.sp,
                        color = colors.onSurfaceVariantSummary,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(
                            text = if (cfg.eventFrequency == FREQ_LOW) "低（当前）" else "低",
                            onClick = { setFreq(FREQ_LOW) { message = it }; refresh() },
                        )
                        TextButton(
                            text = if (cfg.eventFrequency == FREQ_MEDIUM) "中（当前）" else "中",
                            onClick = { setFreq(FREQ_MEDIUM) { message = it }; refresh() },
                        )
                        TextButton(
                            text = if (cfg.eventFrequency == FREQ_HIGH) "高（当前）" else "高",
                            onClick = { setFreq(FREQ_HIGH) { message = it }; refresh() },
                        )
                    }
                    Text(
                        text = "当前：冷却 ${cfg.eventIntervalMin} 分钟 · 每次 tick 概率 ${(cfg.eventChance * 100).toInt()}% · " +
                            "每天最多 ${cfg.eventMaxPerDay} 次（首次评估只记录基线，不立刻抛事件）",
                        fontSize = 11.sp,
                        color = colors.onSurfaceVariantSummary,
                    )
                }
            }

            // ---------------- 数据与隐私 ----------------
            SmallTitle("数据与隐私")
            Card(insideMargin = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "配置、每日去重与随机事件状态只保存在本机 files/proactive.json；" +
                            "日志只记录时段/来源/事件 id，不记录台词正文，不上传。",
                        fontSize = 12.sp,
                        color = colors.onSurfaceVariantSummary,
                    )
                    Text(
                        text = "主动关怀只在 App 可见时运行（回前台尝试问候，前台每 60 秒 tick 一次；" +
                            "离开前台即停止），不注册后台任务、不弹系统通知、不自己播音。" +
                            "Android 端目前使用本地双语模板：不联网查天气、默认不调用本地模型润色。",
                        fontSize = 12.sp,
                        color = colors.onSurfaceVariantSummary,
                    )
                }
            }

            Text(
                text = "提醒与闹钟（含自然语言「明天早上八点叫我」）在 设置 → 提醒 里管理。",
                fontSize = 11.sp,
                color = colors.onSurfaceVariantSummary,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }
    }
}

private fun setFreq(level: String, onMessage: (String) -> Unit) {
    val ok = ProactiveController.setEventFrequency(level)
    onMessage(
        if (ok) {
            "随机事件频率已改为「" + level + "」：" +
                ProactiveRules.frequencyLabel(level)
        } else {
            "未知的频率档位：$level"
        },
    )
}

@Composable
private fun QuietField(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    onValueChange: (String) -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(text = label, fontSize = 11.sp, color = colors.onSurfaceVariantSummary)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(42.dp)
                .background(colors.surfaceVariant, RoundedCornerShape(12.dp))
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicTextField(
                value = value,
                onValueChange = { raw ->
                    // 只允许数字与冒号，最长 5 个字符（HH:MM）；真正校验在保存时做
                    onValueChange(raw.filter { it.isDigit() || it == ':' }.take(5))
                },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                textStyle = TextStyle(
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Medium,
                    fontFamily = FontFamily.Monospace,
                    color = colors.onSurface,
                ),
                cursorBrush = SolidColor(colors.primary),
                decorationBox = { inner ->
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.CenterStart) {
                        if (value.isEmpty()) {
                            Text(text = "HH:MM", fontSize = 18.sp, color = colors.onSurfaceVariantSummary)
                        }
                        inner()
                    }
                },
            )
        }
    }
}
