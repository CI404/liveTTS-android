package com.livetts.android.ui

import android.os.Handler
import android.os.Looper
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.livetts.android.core.memory.CardHistory
import com.livetts.android.core.memory.CardState
import com.livetts.android.core.memory.Diary
import com.livetts.android.core.memory.DiaryDay
import com.livetts.android.core.memory.MemoryEvents
import com.livetts.android.core.memory.MemoryFact
import com.livetts.android.core.memory.MemoryScope
import com.livetts.android.core.memory.MemoryStore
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 记忆与日记面板（三级页，从设置页进入）。
 *
 * 对齐 docs/ASSISTANT_MEMORY.md §6 与鸿蒙 2.0.1 的 MemoryPanel：
 *  - 顶部角色状态：心情 / 关系标签与数值 / 聊过次数 / 认识天数 / 连续天数；
 *  - 关于你的记忆：滚动摘要 + 逐条事实（最新在前，可单条删除）；
 *  - 「清空记忆」：确认后删除 memory.json 与 history.json（最近对话），**日记保留**
 *    （与鸿蒙 doClearMemory 一致：清空的是「记忆」，不是日记）；
 *  - 最近 7 天日记（磁盘保留 14 天，面板按鸿蒙口径只看最近 7 天）。
 *
 * 数据变化后立即刷新：本页的删除 / 清空在操作后直接重读；后台刚完成的一轮对话
 * 通过 [MemoryEvents] 通知（后台线程落盘 → 主线程重读）。prompt 每轮都从磁盘重读，
 * 所以删掉的事实下一轮就不会再注入，不需要额外清缓存。
 */
@Composable
fun MemoryScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val colors = MiuixTheme.colorScheme
    val main = remember { Handler(Looper.getMainLooper()) }
    // 进入面板时锁定当前卡：面板展示期间若在设置里切卡，返回后会重新进入并读取新卡。
    val cardId = remember { MemoryScope.cardId(context) }
    val cardName = remember { MemoryScope.cardName(context) }

    var facts by remember { mutableStateOf<List<MemoryFact>>(emptyList()) }
    var summary by remember { mutableStateOf("") }
    var state by remember { mutableStateOf(CardState.empty(cardId)) }
    var days by remember { mutableStateOf<List<DiaryDay>>(emptyList()) }
    var showClearDialog by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }

    /** 只读重载本卡全部展示数据；文件缺失 / 损坏时各 Store 自己降级为空，不抛异常。 */
    fun refresh() {
        val dir = context.filesDir
        val mem = MemoryStore.load(dir, cardId)
        facts = mem.facts.sortedWith(
            compareByDescending<MemoryFact> { it.updatedAt }.thenByDescending { it.createdAt },
        )
        summary = mem.summary
        state = CardState.load(dir, cardId)
        days = Diary.recent(dir, cardId, Diary.RECENT_DAYS)
    }

    LaunchedEffect(cardId) { refresh() }

    DisposableEffect(cardId) {
        // 对话线程落盘后回调可能不在主线程：这里切回主线程再重读 Compose 状态。
        val off = MemoryEvents.addListener { changed ->
            if (changed == cardId) main.post { refresh() }
        }
        onDispose { off() }
    }

    Scaffold(
        topBar = {
            SmallTopAppBar(
                title = "记忆与日记",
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
            Text(
                text = "当前角色：$cardName",
                fontSize = 12.sp,
                color = colors.onSurfaceVariantSummary,
            )
            if (notice != null) {
                Text(text = notice!!, fontSize = 12.sp, color = colors.primary)
            }

            // ---------------- 角色状态 ----------------
            SmallTitle("角色状态")
            Card(insideMargin = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = CardState.moodLabel(state.mood) + " · " +
                            CardState.affinityLabel(state.affinity) + " " + state.affinity +
                            " · 聊过 " + state.talkCount + " 次",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = if (state.lastTalkAt > 0) {
                            "认识 " + CardState.daysKnown(state) + " 天 · 连续 " + state.streakDays +
                                " 天 · 最近聊天 " + formatTime(state.lastTalkAt)
                        } else {
                            "还没有聊过天。完成一轮对话后，这里会记录心情、关系值与连续天数。"
                        },
                        fontSize = 11.sp,
                        color = colors.onSurfaceVariantSummary,
                    )
                }
            }

            // ---------------- 关于你的记忆 ----------------
            SmallTitle("关于你的记忆")
            Card(insideMargin = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "滚动摘要",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.weight(1f),
                        )
                        if (facts.isNotEmpty() || summary.isNotEmpty()) {
                            TextButton(
                                text = "清空记忆",
                                onClick = { showClearDialog = true },
                                minWidth = 0.dp,
                                minHeight = 28.dp,
                                insideMargin = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                            )
                        }
                    }
                    Text(
                        text = if (summary.isEmpty()) {
                            "还没有滚动摘要。聊过之后，这里会保留最近 3 个话题。"
                        } else {
                            summary
                        },
                        fontSize = 12.sp,
                        color = if (summary.isEmpty()) colors.onSurfaceVariantSummary else colors.onSurface,
                    )
                    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                    if (facts.isEmpty()) {
                        Text(
                            text = "还没有记住关于你的事。聊到「我叫…」「我喜欢…」「生日是…」时，" +
                                "她会记下来（只存在本机）。",
                            fontSize = 12.sp,
                            color = colors.onSurfaceVariantSummary,
                        )
                    } else {
                        facts.forEachIndexed { index, fact ->
                            if (index > 0) HorizontalDivider()
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Text(text = fact.text, fontSize = 13.sp)
                                    Text(
                                        text = MemoryStore.kindLabel(fact.kind) + " · " +
                                            if (fact.source == "llm") "模型抽取" else "本地规则",
                                        fontSize = 10.sp,
                                        color = colors.onSurfaceVariantSummary,
                                    )
                                }
                                TextButton(
                                    text = "删除",
                                    onClick = {
                                        val after = MemoryStore.removeFact(context.filesDir, cardId, fact.id)
                                        notice = "已删除：${fact.text}（本轮之后不再注入）"
                                        facts = after.facts.sortedWith(
                                            compareByDescending<MemoryFact> { it.updatedAt }
                                                .thenByDescending { it.createdAt },
                                        )
                                        summary = after.summary
                                        // 面板若在别处打开 / 后续监听者需要知道数据已变。
                                        MemoryEvents.notifyChanged(cardId)
                                    },
                                    minWidth = 0.dp,
                                    minHeight = 28.dp,
                                    insideMargin = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                )
                            }
                        }
                    }
                }
            }

            // ---------------- 最近 7 天日记 ----------------
            SmallTitle("最近 7 天")
            if (days.isEmpty()) {
                Card(insideMargin = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
                    Text(
                        text = "还没有日记。每天聊过之后，这里会留下最多 3 条要点。",
                        fontSize = 12.sp,
                        color = colors.onSurfaceVariantSummary,
                    )
                }
            } else {
                days.forEach { day ->
                    Card(insideMargin = PaddingValues(horizontal = 16.dp, vertical = 10.dp)) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = day.date,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    text = day.talkCount.toString() + " 轮",
                                    fontSize = 11.sp,
                                    color = colors.onSurfaceVariantSummary,
                                )
                            }
                            day.points.forEach { point ->
                                Text(text = "· " + point, fontSize = 12.sp)
                            }
                        }
                    }
                }
            }

            Card(insideMargin = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
                Text(
                    text = "这些数据只保存在本机这张角色卡的目录里，不上传；删除角色卡会一并删除。" +
                        "清空记忆只删除事实、摘要与最近对话，日记保留。",
                    fontSize = 11.sp,
                    color = colors.onSurfaceVariantSummary,
                )
            }
        }
    }

    if (showClearDialog) {
        Dialog(onDismissRequest = { showClearDialog = false }) {
            Card(insideMargin = PaddingValues(20.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "清空全部记忆？",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = "会删除这张卡记住的全部事实、滚动摘要和最近对话（日记保留）。" +
                            "清空后无法恢复。",
                        fontSize = 13.sp,
                        color = colors.onSurfaceVariantSummary,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(text = "取消", onClick = { showClearDialog = false })
                        TextButton(
                            text = "清空",
                            onClick = {
                                showClearDialog = false
                                MemoryStore.clear(context.filesDir, cardId)
                                CardHistory.clear(context.filesDir, cardId)
                                notice = "已清空这张卡的记忆与最近对话（日记保留）。"
                                refresh()
                                MemoryEvents.notifyChanged(cardId)
                            },
                        )
                    }
                }
            }
        }
    }
}

/** 最近聊天时间（本地时区 yyyy-MM-dd HH:mm）；异常时退回空串，不影响面板。 */
private fun formatTime(ts: Long): String = runCatching {
    SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(ts))
}.getOrDefault("")
