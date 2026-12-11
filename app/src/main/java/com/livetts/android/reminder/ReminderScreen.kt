package com.livetts.android.reminder

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat

/**
 * 提醒设置页（集成阶段的最小实现）。
 *
 * 这不是完整产品界面：只提供"看状态 / 改时间 / 开开关 / 重试 / 重新同步"这几条
 * 让提醒真的能设上、真的会响的路径。所有状态判定都走 [ReminderUi] / [ReminderScheduler] /
 * [ReminderCapability]，页面里不重复实现任何业务规则（见 INTEGRATION.md §5.1）。
 *
 * 刻意没有：台词编辑、闹钟模式勾选、SAF 导入导出 —— 这些属于界面层后续迭代，
 * 与"提醒到底响不响"无关；P2 的 TODO() 在 Store.kt 里原样保留。
 */
@Composable
fun ReminderScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    var state by remember { mutableStateOf(readScreenState(context)) }
    var message by remember { mutableStateOf<String?>(null) }

    // Android 13+ 通知是运行时权限：没它 = 闹钟照响、用户什么都看不见 = 假成功
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) message = "通知权限被拒绝，到点不会有任何提示"
        state = readScreenState(context)
    }
    LaunchedEffect(Unit) {
        val needGrant = Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        if (needGrant) permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    /**
     * 提交一个槽位的新状态。
     *
     * 关键：**必须在副本上改**（[ReminderSlot.copy]），不能就地改已经交给 Composable 渲染的实例。
     * 那些实例是 `var` 字段的 data class，就地改会让 equals 恒等，Compose 认为参数没变就跳过重组，
     * 于是界面停在旧值（实测：连点 +1分 时间不动，但系统里闹钟已经按新时间排上了）。
     */
    fun commit(next: ReminderSlot) {
        val list = state.slots.map { if (it.id == next.id) next else it }
        ReminderStore.save(context, list)
        state = state.copy(slots = list, capability = ReminderCapability.read(context))
    }

    fun setEnabled(slot: ReminderSlot, on: Boolean) {
        val next = slot.copy()
        if (on) {
            // 铁律 1（INTEGRATION.md §5.1）：能力门只拦"从关变开"，开关不许假装变开
            val cap = ReminderCapability.read(context)
            if (!cap.allOk) {
                message = capabilityBanner(cap)
                state = state.copy(capability = cap)
                return
            }
            next.desired = true
            when (val r = ReminderScheduler.schedule(context, next)) {
                is ScheduleResult.Ok ->
                    message = "已注册：${next.label} ${ReminderUi.humanTime(r.triggerAt)}"
                is ScheduleResult.Failed ->
                    // desired 保持 true：用户意图保留，角标显示"未注册"并给重试入口
                    message = "注册失败（${r.code}）：${r.message}"
            }
        } else {
            next.desired = false
            ReminderScheduler.cancel(context, next)
            message = "${next.label} 已关闭"
        }
        commit(next)
    }

    fun shiftTime(slot: ReminderSlot, minutes: Int) {
        val next = slot.copy()
        var total = next.hour * 60 + next.minute + minutes
        total = ((total % 1440) + 1440) % 1440
        next.hour = total / 60
        next.minute = total % 60
        if (next.desired) {
            when (val r = ReminderScheduler.schedule(context, next)) {
                is ScheduleResult.Ok ->
                    message = "${next.label} 改为 ${ReminderUi.humanTime(r.triggerAt)}"
                is ScheduleResult.Failed ->
                    message = "改时间后注册失败（${r.code}）：${r.message}"
            }
        }
        commit(next)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "角色提醒",
                style = MaterialTheme.typography.headlineSmall,
                fontSize = 24.sp,
            )
            TextButton(onClick = onBack) { Text("返回") }
        }

        // ---- 能力门横幅：两个条件分开说，用户才知道该去开哪一个 ----
        if (!state.capability.exactAlarmOk) {
            Text(
                text = "系统还没允许本应用设置精确闹钟，提醒暂时无法生效。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        if (!state.capability.notifyOk) {
            Text(
                text = "通知被关掉了（或「角色提醒」渠道被关闭），到点不会有任何提示。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        state.loadError?.let {
            Text(
                text = it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        state.notice?.let {
            Text(text = it, style = MaterialTheme.typography.bodySmall)
        }
        message?.let {
            Text(text = it, style = MaterialTheme.typography.bodySmall)
        }

        state.slots.forEach { slot ->
            SlotCard(
                slot = slot,
                onShift = { minutes -> shiftTime(slot, minutes) },
                onToggle = { on -> setEnabled(slot, on) },
            )
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(
                onClick = {
                    val r = ReminderScheduler.rescheduleAll(context)
                    message = "已和系统同步：alive=${r.alive} repaired=${r.repaired} " +
                        "failed=${r.failed} missed=${r.missed}" +
                        (r.firstError?.let { " err=$it" } ?: "")
                    state = readScreenState(context)
                }
            ) { Text("重新同步到系统") }
        }

        Text(
            text = "进程被杀（am kill）不影响已注册的闹钟；force-stop 会清空，属于平台设计。",
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
        )
        Button(onClick = onBack) { Text("回到首页") }
    }
}

@Composable
private fun SlotCard(
    slot: ReminderSlot,
    onShift: (Int) -> Unit,
    onToggle: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    // 每次重组重新求值：开关显示的是系统真实状态（probe），不是 desired
    val view = ReminderUi.viewOf(slot, context)
    val badge = when (view.badge) {
        SlotBadge.ACTIVE -> "已生效"
        SlotBadge.NOT_REGISTERED -> "未注册"
        SlotBadge.OFF -> "已关闭"
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(text = slot.label, style = MaterialTheme.typography.titleMedium)
                Text(text = slot.hint, style = MaterialTheme.typography.bodySmall)
            }
            Text(text = badge, style = MaterialTheme.typography.bodySmall)
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            TextButton(onClick = { onShift(-60) }) { Text("-1时") }
            TextButton(onClick = { onShift(-1) }) { Text("-1分") }
            Text(
                text = hourMinuteOf(slot),
                style = MaterialTheme.typography.headlineSmall,
                fontFamily = FontFamily.Monospace,
                fontSize = 26.sp,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = { onShift(1) }) { Text("+1分") }
            TextButton(onClick = { onShift(60) }) { Text("+1时") }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = view.timeNote,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                )
                if (slot.lastFireResult == ReminderScheduler.FIRE_NOTIFY_FAILED) {
                    Text(
                        text = "上次提醒响了，但通知被拦下了。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                if (slot.lastError.isNotBlank()) {
                    Text(
                        text = slot.lastError,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        fontSize = 11.sp,
                    )
                }
                if (view.needsRepair) {
                    TextButton(onClick = { onToggle(true) }) { Text("重试") }
                }
            }
            Switch(checked = view.enabled, onCheckedChange = onToggle)
        }
    }
}

/** 页面状态：一次性读完，避免在 Composable 里做 IO */
private data class ReminderScreenState(
    val slots: List<ReminderSlot>,
    val capability: ReminderCapability,
    val notice: String?,
    val loadError: String?
)

private fun readScreenState(context: Context): ReminderScreenState {
    val loaded = ReminderStore.load(context)
    val slots = loaded.slots
    // 铁律 7：错过提示只出现一次 —— consumeMissedNotice 会就地清空，所以这里必须落盘
    val notice = ReminderUi.consumeMissedNotice(slots)
    if (notice != null) ReminderStore.save(context, slots)
    return ReminderScreenState(
        slots = slots,
        capability = ReminderCapability.read(context),
        notice = notice,
        loadError = loaded.error
    )
}

private fun hourMinuteOf(slot: ReminderSlot): String {
    val hh = if (slot.hour < 10) "0${slot.hour}" else "${slot.hour}"
    val mm = if (slot.minute < 10) "0${slot.minute}" else "${slot.minute}"
    return "$hh:$mm"
}

private fun capabilityBanner(cap: ReminderCapability): String = when {
    !cap.exactAlarmOk -> "系统还没允许本应用设置精确闹钟，先解决这个才能开提醒。"
    !cap.notifyOk -> "通知被关掉了，开了也不会响，先去开启通知。"
    else -> "能力检查未通过"
}
