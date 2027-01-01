package com.livetts.android.space

import android.content.ClipData
import android.content.ClipboardManager
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.livetts.android.ui.LivettsPalette as P
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 计划/笔记数据损坏时的提示与恢复入口（纯展示薄壳；数据逻辑全部在 [SpaceStore]）。
 *
 * 接入方式（DS-04 / Lead，在 SpaceScreen.kt 顶部内容列里加一行即可）：
 * ```
 * DataRecoveryBanner(store) { rows = it }
 * ```
 *  - 数据健康且没有隔离副本时**不渲染任何东西**（零占位）。
 *  - `onRowsChanged` 在“恢复/清除”后回调，传入最新的 `store.items()`；不传则只刷新 banner 自身。
 *  - 恢复只接受可解码的隔离原文或最近一次可用的 `rollback` 备份；清除需二次确认并提示先复制原文。
 *    读取路径绝不覆盖原始 `items`；本 banner 也不会自动清除/自动恢复，全部要用户点按。
 */
@Composable
internal fun DataRecoveryBanner(store: SpaceStore, onRowsChanged: (List<Item>) -> Unit = {}) {
    val ctx = LocalContext.current
    var tick by remember { mutableStateOf(0) }
    var confirmClear by remember { mutableStateOf(false) }
    // tick 仅用于操作后强制重读 store 状态
    val notice = remember(tick) { store.damageNotice }
    val text = notice ?: return
    val corrupt = remember(tick) { store.itemsCorrupt }
    val canRecover = remember(tick) { store.canRecover }
    val quarantined = remember(tick) { store.quarantinedRaw }
    val at = remember(tick) { store.quarantinedAt }
    fun refresh() {
        onRowsChanged(store.items())
        tick++
    }
    Column(
        Modifier.fillMaxWidth().background(P.cardHighest, RoundedCornerShape(18.dp)).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text("数据保护提示", color = P.error, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
        Text(text, color = P.text, fontSize = 14.sp, lineHeight = 21.sp)
        if (quarantined != null) {
            val whenText = if (at > 0L) "（" + Instant.ofEpochMilli(at)
                .atZone(ZoneId.systemDefault())
                .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")) + "）" else ""
            Text(
                "损坏原文已隔离保存" + whenText + "；可先复制保存，再清除隔离数据。",
                color = P.textSecondary, fontSize = 13.sp, lineHeight = 19.sp
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (canRecover) RecoveryAction("尝试恢复", true) {
                val ok = store.recover()
                ctx.toast(if (ok) "已恢复计划与笔记" else "无法自动恢复，请先复制损坏数据")
                refresh()
            }
            if (quarantined != null && quarantined.isNotEmpty()) RecoveryAction("复制损坏数据", false) {
                val ok = runCatching {
                    val cm = ctx.getSystemService(ClipboardManager::class.java)
                    cm?.setPrimaryClip(ClipData.newPlainText("Livetts 损坏数据", quarantined))
                    cm != null
                }.getOrDefault(false)
                ctx.toast(if (ok) "已复制损坏数据原文，可粘贴到备忘录保存" else "复制失败，请稍后重试")
            }
            if (quarantined != null || corrupt) RecoveryAction("清除…", false) { confirmClear = true }
        }
    }
    if (confirmClear) {
        val clearBody = if (corrupt) {
            val tail = if (store.rollback() != null) "当前列表会改用最近一次回退备份。" else "当前列表会变为空。"
            "将丢弃损坏的计划与笔记原文及其隔离副本；" + tail +
                "此操作不可恢复，建议先“复制损坏数据”留档。"
        } else {
            "将丢弃隔离的损坏数据副本；当前计划与笔记不受影响。此操作不可恢复，建议先“复制损坏数据”留档。"
        }
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("清除损坏数据？", color = P.text, fontWeight = FontWeight.SemiBold) },
            text = {
                Text(clearBody, color = P.textSecondary, fontSize = 14.sp, lineHeight = 21.sp)
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmClear = false
                    val changed = store.discardQuarantine()
                    ctx.toast(if (changed) "已清除损坏数据" else "没有需要清除的数据")
                    refresh()
                }) { Text("确认清除", color = P.error) }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("取消", color = P.text) } }
        )
    }
}

@Composable
private fun RecoveryAction(label: String, primary: Boolean, action: () -> Unit) {
    Surface(
        onClick = action,
        shape = RoundedCornerShape(14.dp),
        color = if (primary) P.primary else P.pill
    ) {
        Box(Modifier.heightIn(min = 44.dp).padding(horizontal = 14.dp, vertical = 9.dp), contentAlignment = Alignment.Center) {
            Text(label, color = if (primary) P.onPrimary else P.text, fontSize = 14.sp, fontWeight = FontWeight.Medium)
        }
    }
}

private fun android.content.Context.toast(message: String) {
    runCatching { Toast.makeText(this, message, Toast.LENGTH_SHORT).show() }
}
