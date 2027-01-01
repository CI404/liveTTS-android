package com.livetts.android.reminder

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTopAppBar
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextButtonColors
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.basic.ArrowRight
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 提醒设置页（集成阶段的最小实现）。
 *
 * 这不是完整产品界面：只提供"看状态 / 改时间 / 开开关 / 重试 / 重新同步"这几条
 * 让提醒真的能设上、真的会响的路径。所有状态判定都走 [ReminderUi] / [ReminderScheduler] /
 * [ReminderCapability]，页面里不重复实现任何业务规则（见 INTEGRATION.md §5.1）。
 *
 * 刻意没有：台词编辑、闹钟模式勾选、SAF 导入导出 —— 这些属于界面层后续迭代，
 * 与"提醒到底响不响"无关；P2 的 TODO() 在 Store.kt 里原样保留。
 *
 * A6: 视图层换成了 Miuix（Card / BasicComponent / Switch / TextButton / TopAppBar）。
 * 下面 commit()/setEnabled()/shiftTime()/readScreenState() 与调度器调用一行未改，
 * 只替换了渲染。
 */
@Composable
fun ReminderScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    var state by remember { mutableStateOf(readScreenState(context)) }
    var message by remember { mutableStateOf<String?>(null) }
    // 一次性提醒列表（语音设的；取消后立即刷新）
    var pendingList by remember { mutableStateOf(ReminderStore.load(context).pending) }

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

    // 打开提醒页时把 pending 重新对账到系统：重复提醒按当前时区续排下一次；
    // 被 force-stop / 系统清掉的闹钟也在这里补回来（一次性已过期的不补发）。
    LaunchedEffect(Unit) {
        val healed = withContext(Dispatchers.IO) {
            runCatching { ReminderScheduler.healPending(context) }.getOrNull()
        }
        if (healed != null) {
            pendingList = ReminderStore.load(context).pending
            if (healed.rescheduled > 0 || healed.failed > 0) {
                message = "已重新同步待触发提醒：重排 ${healed.rescheduled} 条" +
                    (if (healed.failed > 0) "，失败 ${healed.failed} 条" else "") +
                    (if (healed.expired > 0) "，已过期 ${healed.expired} 条" else "")
            }
        }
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

    /** 修改一条 pending 的重复类型（保持同一 seq；失败不改盘、不动旧闹钟）。 */
    fun changeRepeat(entry: PendingOneShot, newRepeat: String) {
        when (val r = ReminderScheduler.updatePendingRepeat(context, entry, newRepeat)) {
            is ScheduleResult.Ok -> {
                pendingList = ReminderStore.load(context).pending
                val updated = pendingList.firstOrNull { it.seq == entry.seq } ?: entry
                message = "已改为「${updated.repeatLabelZh()}」，下次 ${ReminderUi.humanTime(r.triggerAt)}"
            }
            is ScheduleResult.Failed ->
                message = "改重复规则失败（${r.code}）：${r.message}"
        }
    }

    val colors = MiuixTheme.colorScheme
    /**
     * 「用当前人格生成台词」——**只在用户点按钮时**调一次生成。
     *
     * 三条纪律：
     *  1. **后台线程**：`ReminderConfig.sayProvider` 是同步的，主线程调会 ANR
     *     （provider 自己也会拒绝主线程调用并返回 null）；
     *  2. **保存/响铃路径绝不调用它**（铁律 3：台词在设置时定稿，响铃时进程可能刚被拉起）；
     *  3. 结果落到槽位 `content` 并 `commit()` 落盘；失败时填入内置默认台词并如实显示原因。
     */
    fun generateContentFor(slot: ReminderSlot) {
        message = "正在用当前人格生成台词…"
        Thread({
            val pair = ReminderUi.generateContent(slot)
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                commit(slot.copy(content = pair.first))
                message = "已填入：${pair.first}（${pair.second}）"
            }
        }, "livetts-reminder-gen").start()
    }

    val hasCapabilityWarning = !state.capability.exactAlarmOk || !state.capability.notifyOk

    Scaffold(
        topBar = {
            SmallTopAppBar(
                title = "角色提醒",
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = MiuixIcons.Basic.ArrowRight,
                            contentDescription = "返回",
                            modifier = Modifier
                                .rotate(180f)
                                .size(14.dp),
                        )
                    }
                },
            )
        },
        containerColor = colors.surface,
    ) { innerPadding ->
        // 宽屏/横屏下内容最宽 760dp 并居中，和设置页、陪伴空间保持同一版心。
        Box(Modifier.padding(innerPadding).fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Column(
            modifier = Modifier
                .widthIn(max = 760.dp)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // ---- 能力门横幅：两个条件分开说，用户才知道该去开哪一个 ----
            if (hasCapabilityWarning || state.loadError != null) {
                Card(
                    colors = CardDefaults.defaultColors(
                        color = colors.errorContainer,
                        contentColor = colors.onErrorContainer,
                    ),
                    insideMargin = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
                ) {
                    Text(
                        text = "提醒暂时无法生效",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    if (!state.capability.exactAlarmOk) {
                        Text(
                            text = "系统还没允许本应用设置精确闹钟，提醒暂时无法生效。",
                            fontSize = 13.sp,
                            modifier = Modifier.padding(top = 6.dp),
                        )
                    }
                    if (!state.capability.notifyOk) {
                        Text(
                            text = "通知被关掉了（或「角色提醒」渠道被关闭），到点不会有任何提示。",
                            fontSize = 13.sp,
                            modifier = Modifier.padding(top = 6.dp),
                        )
                    }
                    state.loadError?.let {
                        Text(
                            text = it,
                            fontSize = 13.sp,
                            modifier = Modifier.padding(top = 6.dp),
                        )
                    }
                }
            }

            state.notice?.let {
                Text(
                    text = it,
                    fontSize = 13.sp,
                    color = colors.onBackgroundVariant,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }
            // 固定高度占位：操作提示出现/消失时不再把下面的卡片整体推移。
            // （改版实测：连点 +1分 时提示插入一行，按钮下移约 26dp，靠手感连点会点空。）
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 18.dp),
            ) {
                message?.let {
                    Text(
                        text = it,
                        fontSize = 13.sp,
                        color = colors.onBackgroundVariant,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }
            }

            state.slots.forEach { slot ->
                SlotCard(
                    slot = slot,
                    onShift = { minutes -> shiftTime(slot, minutes) },
                    onToggle = { on -> setEnabled(slot, on) },
                    onGenerate = { generateContentFor(slot) },
                )
            }


            // ---------------- 一次性提醒（语音设的提醒；以前不可见/不可取消） ----------------
            pendingList.forEach { entry ->
                Card(
                    // 页面已有 16dp 左右边距，这里不再叠加 16dp，否则一次性提醒卡比槽位卡窄一截。
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    insideMargin = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = formatPending(entry),
                                fontSize = 14.sp,
                            )
                            Text(
                                text = entry.text + if (entry.expired()) "（已过期）" else "",
                                fontSize = 12.sp,
                                color = colors.onBackgroundVariant,
                            )
                        }
                        TextButton(
                            text = "取消",
                            onClick = {
                                val ok = ReminderScheduler.cancelOneShot(context, entry)
                                message = if (ok) "已取消 ${formatPending(entry)}" else "取消失败：见日志"
                                pendingList = ReminderStore.load(context).pending
                            },
                        )
                    }
                    // 重复类型编辑（P2）：仅一次 / 每天 / 每周 / 工作日 / 周末 / 每月。
                    // 每周默认取当前触发日的星期；每月默认取当前触发日的几号（见 ReminderRepeat.retarget）。
                    FlowRow(
                        modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalArrangement = Arrangement.spacedBy(0.dp),
                    ) {
                        REPEAT_CHOICES.forEach { (rep, label) ->
                            val selected = ReminderRepeat.normalize(entry.repeat) == rep
                            TextButton(
                                text = if (selected) "✓$label" else label,
                                onClick = { if (!selected) changeRepeat(entry, rep) },
                                minWidth = 0.dp,
                                minHeight = 40.dp,
                                colors = if (selected) {
                                    ButtonDefaults.textButtonColors(
                                        color = colors.primary,
                                        textColor = colors.onPrimary,
                                    )
                                } else {
                                    ButtonDefaults.textButtonColors(
                                        color = colors.secondaryContainerVariant,
                                        textColor = colors.onSecondaryVariant,
                                    )
                                },
                                insideMargin = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            )
                        }
                    }
                }
            }
            if (pendingList.isEmpty()) {
                Text(
                    text = "待触发提醒：还没有（说「明天早上八点叫我」或「每天八点提醒我」即可）",
                    fontSize = 12.sp,
                    color = colors.onBackgroundVariant,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
                )
            }
            TextButton(
                text = "重新同步到系统",
                onClick = {
                    val r = ReminderScheduler.rescheduleAll(context)
                    message = "已和系统同步：alive=${r.alive} repaired=${r.repaired} " +
                        "failed=${r.failed} missed=${r.missed}" +
                        (r.firstError?.let { " err=$it" } ?: "")
                    state = readScreenState(context)
                },
            )

            Text(
                text = "进程被杀（am kill）不影响已注册的闹钟；force-stop 会清空，属于平台设计。",
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                color = colors.onBackgroundVariant,
                modifier = Modifier.padding(horizontal = 4.dp),
            )

            Button(
                onClick = onBack,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColorsPrimary(),
            ) {
                Text("回到首页")
            }
        }
        }
    }
}

@Composable
private fun SlotCard(
    slot: ReminderSlot,
    onShift: (Int) -> Unit,
    onToggle: (Boolean) -> Unit,
    onGenerate: () -> Unit = {},
) {
    val context = LocalContext.current
    // 每次重组重新求值：开关显示的是系统真实状态（probe），不是 desired
    val view = ReminderUi.viewOf(slot, context)
    val colors = MiuixTheme.colorScheme
    val badge = when (view.badge) {
        SlotBadge.ACTIVE -> "已生效"
        SlotBadge.NOT_REGISTERED -> "未注册"
        SlotBadge.OFF -> "已关闭"
    }
    val badgeColor = when (view.badge) {
        SlotBadge.ACTIVE -> colors.primary
        SlotBadge.NOT_REGISTERED -> colors.error
        SlotBadge.OFF -> colors.onBackgroundVariant
    }
    val stepColors = ButtonDefaults.textButtonColors(
        color = colors.secondaryContainerVariant,
        textColor = colors.onSecondaryVariant,
    )

    Card {
        BasicComponent(
            title = slot.label,
            summary = slot.hint,
            insideMargin = PaddingValues(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 10.dp),
            endActions = {
                Text(text = badge, fontSize = 12.sp, color = badgeColor)
                Spacer(Modifier.width(12.dp))
                Switch(checked = view.enabled, onCheckedChange = onToggle)
            },
        )

        HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))

        // 时间步进器：360dp/大字号下「-1时 -1分 07:30 +1分 +1时」一行放不下会把时间挤成两行，
        // 这里只在确实放得下（宽屏且常规字号）时用单行，其余情况时间单独一行、按钮自动换行。
        val inline = LocalConfiguration.current.screenWidthDp >= 420 && LocalDensity.current.fontScale <= 1.15f
        if (inline) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 6.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StepButton(text = "-1时", colors = stepColors) { onShift(-60) }
                StepButton(text = "-1分", colors = stepColors) { onShift(-1) }
                Text(
                    text = hourMinuteOf(slot),
                    modifier = Modifier.weight(1f),
                    textAlign = TextAlign.Center,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 26.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                )
                StepButton(text = "+1分", colors = stepColors) { onShift(1) }
                StepButton(text = "+1时", colors = stepColors) { onShift(60) }
            }
        } else {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = hourMinuteOf(slot),
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = TextAlign.Center,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 26.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                )
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    StepButton(text = "-1时", colors = stepColors) { onShift(-60) }
                    StepButton(text = "-1分", colors = stepColors) { onShift(-1) }
                    StepButton(text = "+1分", colors = stepColors) { onShift(1) }
                    StepButton(text = "+1时", colors = stepColors) { onShift(60) }
                }
            }
        }

        Column(
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = view.timeNote,
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
                color = colors.onBackgroundVariant,
            )
            // 当前台词（用户在这里能看到"她到点会说什么"）
            if (slot.content.isNotBlank()) {
                Text(
                    text = "台词：" + slot.content.replace("|||", "｜"),
                    fontSize = 11.sp,
                    color = colors.onBackgroundVariant,
                )
            }
            // 「用当前人格生成」：只在用户点它时才跑 LLM（铁律 3）
            TextButton(
                text = "用当前人格生成台词",
                onClick = onGenerate,
                minWidth = 0.dp,
                minHeight = 32.dp,
                insideMargin = PaddingValues(horizontal = 12.dp, vertical = 2.dp),
            )
            if (slot.lastFireResult == ReminderScheduler.FIRE_NOTIFY_FAILED) {
                Text(
                    text = "上次提醒响了，但通知被拦下了。",
                    fontSize = 12.sp,
                    color = colors.error,
                )
            }
            if (slot.lastError.isNotBlank()) {
                Text(
                    text = slot.lastError,
                    fontSize = 11.sp,
                    color = colors.error,
                )
            }
            if (view.needsRepair) {
                TextButton(
                    text = "重试",
                    onClick = { onToggle(true) },
                    minWidth = 0.dp,
                    minHeight = 32.dp,
                    insideMargin = PaddingValues(horizontal = 12.dp, vertical = 2.dp),
                )
            }
        }
    }
}

@Composable
private fun StepButton(
    text: String,
    colors: TextButtonColors,
    onClick: () -> Unit,
) {
    TextButton(
        text = text,
        onClick = onClick,
        // 触摸目标从 44x34 提到 48x48（Android 可点区域下限），减少连点/误触。
        minWidth = 48.dp,
        minHeight = 48.dp,
        colors = colors,
        insideMargin = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
    )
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
/** 重复类型编辑按钮（顺序固定；标签短，窄屏/大字号用 FlowRow 自动换行）。 */
private val REPEAT_CHOICES: List<Pair<String, String>> = listOf(
    ReminderRepeat.NONE to "仅一次",
    ReminderRepeat.DAILY to "每天",
    ReminderRepeat.WEEKLY to "每周",
    ReminderRepeat.WEEKDAYS to "工作日",
    ReminderRepeat.WEEKENDS to "周末",
    ReminderRepeat.MONTHLY to "每月",
)

/** 待触发提醒的时间文案：一次性 = 今天/明天/后天 HH:mm；重复 = 规则 + HH:mm（下次 明天 08:00）。 */
private fun formatPending(entry: PendingOneShot): String {
    val zone = java.time.ZoneId.systemDefault()
    if (entry.isRepeating) {
        val h = ReminderRepeat.effectiveHour(entry, zone)
        val m = ReminderRepeat.effectiveMinute(entry, zone)
        val hm = String.format("%02d:%02d", h, m)
        val next = if (entry.at > 0L) "（下次 ${ReminderUi.humanTime(entry.at)}）" else ""
        return "${entry.repeatLabelZh()} $hm$next"
    }
    val t = java.time.Instant.ofEpochMilli(entry.at).atZone(zone)
    val today = java.time.LocalDate.now(zone)
    val day = when (java.time.temporal.ChronoUnit.DAYS.between(today, t.toLocalDate())) {
        0L -> "今天"
        1L -> "明天"
        2L -> "后天"
        else -> "${t.monthValue} 月 ${t.dayOfMonth} 日"
    }
    return String.format("%s %02d:%02d", day, t.hour, t.minute)
}
