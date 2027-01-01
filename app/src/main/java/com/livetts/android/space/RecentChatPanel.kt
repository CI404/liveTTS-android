package com.livetts.android.space

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.livetts.android.core.Companion
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 「记忆与日记」页里的「最近对话」小节（DS-14，对齐鸿蒙 `RecentChatPanel`）。
 *
 * 只读展示当前角色保存在本机的最近对话（`companion_<card>` 偏好的 `chat` 键，最多 20 轮，
 * 由 `Dialogue.record` 在每轮对话后写入），并提供：
 *  - 清空当前角色的最近对话（只删该角色 `chat` 键 + 内存会话；事实/记忆/日记/角色状态/计划/提醒保留）；
 *  - 清空全部角色的最近对话（内置角色 + 卡目录下所有角色，逐个只删 `chat` 键；理由与二次确认在
 *    [RecentClearFlow] / [executeRecentClear]）。
 * 本组件不放文件逻辑：展示状态与确认回调都在这里，落盘在 core/Dialogue.kt + core/Companion.kt。
 * 只读列表不提供编辑/发送，也不把这些内容注入提示词（与鸿蒙「只读查看」语义一致）。
 */
@Composable
internal fun RecentChatPanel(id: String?, name: String) {
    val ctx = LocalContext.current
    var turns by remember(id) { mutableStateOf(Companion.recentChat(ctx, id)) }
    var open by rememberSaveable { mutableStateOf(false) }
    var clear by remember { mutableStateOf(RecentClearStep.NONE) }
    val scope = rememberCoroutineScope()
    Panel {
        Label("最近对话", true)
        Label(
            "本角色保存在本机的最近 ${turns.size} 轮对话 · 最多保留 ${Companion.RECENT_MAX_TURNS} 轮；" +
                "清空不影响已记住的事实与每日日记。"
        )
        Label(
            "隐私提示：含敏感内容的对话原文仍保存在本机，可在本面板查看或清空；" +
                "命中敏感词规则的对话不会进入后续提示词，也不会用于记忆提取。"
        )
        if (turns.isEmpty()) {
            Label("还没有可查看的对话记录。完成一次对话后，回到这里查看。")
        } else {
            Line {
                Pill(if (open) "收起最近对话" else "查看最近对话") { open = !open }
                Pill("清空对话") { clear = RecentClearFlow.request(clear, false) }
            }
            if (open) {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    turns.forEach { t ->
                        val time = RecentChatFormat.timeLabel(t.at)
                        if (time.isNotEmpty()) Label(time)
                        Label("你：" + t.user, color = ink)
                        val reply = t.zh.ifBlank { t.jp }
                        if (reply.isNotBlank()) Label("她：" + reply, color = ink)
                    }
                }
            }
        }
        Line {
            Pill("清空全部角色的对话记录") { clear = RecentClearFlow.request(clear, true) }
        }
    }
    if (clear != RecentClearStep.NONE) {
        Confirm(RecentClearFlow.title(clear), RecentClearFlow.body(clear, name), { clear = RecentClearStep.NONE }) {
            if (!RecentClearFlow.confirmed(clear)) {
                clear = RecentClearFlow.request(clear, true)
            } else {
                val all = clear == RecentClearStep.ALL_SECOND
                clear = RecentClearStep.NONE
                scope.launch {
                    withContext(Dispatchers.IO) { executeRecentClear(ctx, id, all) }
                    turns = Companion.recentChat(ctx, id)
                    ctx.tip(if (all) "已清空全部角色的最近对话" else "已清空最近对话")
                }
            }
        }
    }
}
