package com.livetts.android.core.nlreminder

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.livetts.android.reminder.PendingOneShot
import com.livetts.android.reminder.ReminderConfig
import com.livetts.android.reminder.ReminderPermissions
import com.livetts.android.reminder.ReminderReceiver
import com.livetts.android.reminder.ReminderScheduler
import com.livetts.android.reminder.ReminderStore
import com.livetts.android.reminder.ScheduleResult
import java.io.File
import java.time.ZoneId

/**
 * NLReminder 在 Android 上的执行层（对齐 `NLReminder.ets` 的 `class NLReminder`）。
 *
 * 纯解析在 [ReminderParseResult] / [parseReminderText]；本对象负责：
 *  - `shouldIntercept` / `parse` / `handle`（对话链路入口，永不抛异常）；
 *  - 创建：复用现有 `ReminderScheduler.scheduleOneShotRecorded`（AlarmManager + `reminders.json` pending），
 *    NL 创建的提醒因此天然出现在「提醒」页的一次性提醒列表里，可看可取消；闹钟用 `setAlarmClock`；
 *  - 取消：只取消本服务创建并记在 `nl_reminders.json` 的记录，按标题（互相包含）或 hour/minute 匹配；
 *  - 重复规则（每天/每周/工作日/周末/每月）落地方式 = **触发后重排下一次**：
 *      · 下一次在 7 天内 → 作为一条 pending（`ReminderScheduler.scheduleOneShotRecorded`）真实排进 AlarmManager；
 *      · 下一次超过 7 天（每月 / 下周五等远期）→ 先挂一个「再排」闹钟（[ACTION_NL_ARM]，requestCode 6000+id），
 *        到点前 6 天左右由 Receiver 回调 [onArmFired] 再把它变成普通 pending。
 *    触发（[onOneShotFired]）时按规则用 [nextTriggerAfter] 算下一次并重排；记录里的 `at` 永远是下一次触发时刻。
 *    这样既不改现有 pending 的「最远 7 天」约束（lead 决策），又保证系统里始终有一条 dumpsys 可见的排程。
 *  - 一次性 NL 提醒的下一次超过 7 天 → 如实失败（沿用 Android 7 天上限，不静默截断）。
 */
data class ReminderHandleResult(
    /** true = 认出了提醒/闹钟/取消指令并已尝试处理（成败看 ok/error）；false = 没解析出可靠时间/不是提醒，confirmText 是追问 */
    var handled: Boolean,
    var ok: Boolean,
    var action: String,
    var at: Long?,
    var repeat: String,
    var title: String,
    /** Android 上没有系统 reminderId：返回 `nl_reminders.json` 里的记录 id（失败 / 取消为 -1） */
    var reminderId: Int,
    /** 本次取消成功的条数 */
    var cancelled: Int,
    var confirmText: String,
    var confirmJa: String,
    /** 失败原因（ok=false 且 handled=true 时非空） */
    var error: String,
    var reason: String,
)

object NlReminderService {

    /** 重复规则「再排」闹钟的广播 action（显式发给 ReminderReceiver，不导出） */
    const val ACTION_NL_ARM = "com.livetts.android.action.NL_REARM"
    const val EXTRA_NL_ID = "livetts.nl_id"

    /** 再排闹钟的 requestCode 段：6000 + id（避开槽位 1000+ / 一次性 2000+ / 打开 App 3000+） */
    private const val REQUEST_BASE_NL_ARM = 6000

    /** 下一次触发比这个阈值更远时，先挂再排闹钟（比 pending 的 7 天上限更保守一点） */
    private const val REARM_DAYS = 6L
    private const val DAY_MS = 86400_000L

    private val lock = Any()

    // ------------------------------------------------------------------
    // 纯函数转发
    // ------------------------------------------------------------------

    fun parse(
        text: String,
        nowMs: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): ReminderParseResult = parseReminderText(text, nowMs, zone)

    /** 这句话是否该由 NL 提醒接管（提醒/闹钟/取消关键词，或「时间 + 事项」命令） */
    fun shouldIntercept(
        text: String,
        nowMs: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): Boolean = nlLooksLikeReminderCommand(text, nowMs, zone)

    fun listRecords(context: Context): List<NlReminderRecord> =
        NlReminderStore.load(context.applicationContext.filesDir).records

    // ------------------------------------------------------------------
    // 入口：解析 → 创建 / 取消 / 追问（永不抛异常）
    // ------------------------------------------------------------------

    fun handle(
        context: Context,
        text: String,
        nowMs: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): ReminderHandleResult {
        val app = context.applicationContext
        val p = try {
            parseReminderText(text, nowMs, zone)
        } catch (t: Throwable) {
            ReminderConfig.log("nl: parse crashed ${t.javaClass.simpleName}: ${t.message}")
            return ReminderHandleResult(
                handled = false, ok = false, action = ACT_NONE, at = null, repeat = REPEAT_NONE, title = "",
                reminderId = -1, cancelled = 0,
                confirmText = "这个时间我没听清。请说一个明确的时间，比如「明早7点叫我」「每天8点提醒我吃药」。",
                confirmJa = "いつおしらせすればいい？じかんをいってね。",
                error = "", reason = "none:no-time",
            )
        }
        if (p.action == ACT_NONE) {
            return ReminderHandleResult(
                handled = false, ok = false, action = ACT_NONE, at = null, repeat = REPEAT_NONE, title = p.title,
                reminderId = -1, cancelled = 0, confirmText = p.confirmText, confirmJa = p.confirmJa,
                error = "", reason = p.reason,
            )
        }
        return try {
            if (p.action == ACT_CANCEL) cancelParsed(app, p) else createParsed(app, p, nowMs)
        } catch (t: Throwable) {
            ReminderConfig.log("nl: handle crashed ${t.javaClass.simpleName}: ${t.message}")
            ReminderHandleResult(
                handled = true, ok = false, action = p.action, at = p.at, repeat = p.repeat, title = p.title,
                reminderId = -1, cancelled = 0,
                confirmText = "没能设上提醒：${t.message ?: t.javaClass.simpleName}",
                confirmJa = "ごめん、せっていできなかったわ。",
                error = t.message ?: t.javaClass.simpleName, reason = "fail:exception",
            )
        }
    }

    private fun createParsed(app: Context, p: ReminderParseResult, nowMs: Long): ReminderHandleResult {
        val out = ReminderHandleResult(
            handled = true, ok = false, action = p.action, at = p.at, repeat = p.repeat, title = p.title,
            reminderId = -1, cancelled = 0, confirmText = p.confirmText, confirmJa = p.confirmJa,
            error = "", reason = p.reason,
        )
        // 通知没开：鸿蒙侧在拿到系统 Ability 上下文时会先拉起授权弹窗再失败；
        // Android 的对话线程没有 Activity 可拉起运行时权限，这里仍把闹钟真实排上（不丢提醒），
        // 但成功文案里明确提示「通知关着，到点可能看不到」——不假装一切正常。
        val notificationsOn = ReminderPermissions.notificationsEnabled(app)
        val at = p.at
        if (at == null) {
            out.error = "没有可靠时间"
            out.confirmText = p.confirmText
            out.reason = "none:no-time"
            return out
        }
        if (!ReminderScheduler.canScheduleExact(app)) {
            out.error = ReminderScheduler.E_NO_EXACT_PERM
            out.confirmText = "没能设上提醒：系统还没允许本应用设置精确闹钟"
            out.confirmJa = "ごめん、せっていできなかったわ。"
            out.reason = "fail:publish"
            return out
        }
        val repeating = p.repeat != REPEAT_NONE
        val withinRange = at - nowMs <= ReminderConfig.ONESHOT_MAX_AHEAD_MS
        if (!repeating && !withinRange) {
            // 一次性超过 7 天：沿用 Android 侧的 7 天上限，明确拒绝（不静默截断）
            out.error = "最远只能设到 7 天内"
            out.confirmText = "没能设上提醒：最远只能设到 7 天内，请说一个近一点的时间。"
            out.confirmJa = "ごめん、せっていできなかったわ。"
            out.reason = "fail:too-far"
            return out
        }
        synchronized(lock) {
            val dir = app.filesDir
            val records = NlReminderStore.load(dir).records
            val id = (records.maxOfOrNull { it.id } ?: 0) + 1
            val createdAt = nowMs
            val notifTitle = notifTitleOf(p.action)
            val pendingText = pendingTextOf(p.title, p.action, p.repeat, p.daysOfWeek, p.monthDay)

            var rec: NlReminderRecord
            if (!withinRange) {
                // 重复规则的下一次超过 7 天：先挂「再排」闹钟
                val armAt = at - REARM_DAYS * DAY_MS
                if (!scheduleArm(app, id, armAt)) {
                    return failResult(out, "再排闹钟设置失败", "fail:publish")
                }
                rec = NlReminderRecord(
                    id = id, action = p.action, title = p.title, at = at, repeat = p.repeat,
                    hour = p.hour, minute = p.minute, daysOfWeek = p.daysOfWeek.toList(), monthDay = p.monthDay,
                    createdAt = createdAt, seq = -1, armAt = armAt,
                )
            } else {
                when (val r = ReminderScheduler.scheduleOneShotRecorded(
                    app, at, notifTitle, pendingText, asAlarmClock = p.action == ACT_ALARM,
                )) {
                    is ScheduleResult.Ok -> {
                        rec = NlReminderRecord(
                            id = id, action = p.action, title = p.title, at = at, repeat = p.repeat,
                            hour = p.hour, minute = p.minute, daysOfWeek = p.daysOfWeek.toList(), monthDay = p.monthDay,
                            createdAt = createdAt, seq = r.seq, armAt = 0L,
                        )
                    }
                    is ScheduleResult.Failed -> {
                        return failResult(out, "${r.code}: ${r.message}", "fail:publish")
                    }
                }
            }
            val saveErr = NlReminderStore.save(dir, records + rec)
            out.ok = true
            out.reminderId = id
            out.reason = "published"
            val warning = if (notificationsOn) {
                ""
            } else {
                "（提醒已设好，但通知目前是关着的，到点可能看不到提示；请到系统设置里打开本应用的通知。）"
            }
            if (saveErr != null) {
                // 提醒已经注册成功；索引写失败只影响「语音取消」，如实告知但不谎报失败
                out.reminderId = id
                return out.copy(confirmText = p.confirmText + warning + "（${saveErr}，之后可能无法用语音取消）")
            }
            ReminderConfig.log(
                "nl: published action=${p.action} schedule=${p.schedule} repeat=${p.repeat} id=$id",
            )
            if (warning.isNotEmpty()) out.confirmText = p.confirmText + warning
            return out
        }
    }

    private fun failResult(out: ReminderHandleResult, error: String, reason: String): ReminderHandleResult =
        out.copy(
            ok = false,
            error = error,
            reason = reason,
            confirmText = "没能设上提醒：$error",
            confirmJa = "ごめん、せっていできなかったわ。",
        )

    // ------------------------------------------------------------------
    // 取消（只取消 NL 服务创建、记在 nl_reminders.json 里的提醒）
    // ------------------------------------------------------------------

    private fun cancelParsed(app: Context, p: ReminderParseResult): ReminderHandleResult {
        synchronized(lock) {
            val dir = app.filesDir
            val all = NlReminderStore.load(dir).records
            val targets = all.filter { rec ->
                when {
                    p.title.isNotEmpty() -> rec.title.isNotEmpty() &&
                        (rec.title.contains(p.title) || p.title.contains(rec.title))
                    p.hour >= 0 -> rec.hour == p.hour && rec.minute == p.minute
                    else -> true
                }
            }
            if (targets.isEmpty()) {
                val confirm = when {
                    p.title.isNotEmpty() ->
                        "没有找到和「${p.title}」有关的提醒。我只管用对话设的提醒；固定槽位请到「提醒设置」里改。"
                    p.hour >= 0 ->
                        "没有找到 ${pad2(p.hour)}:${pad2(p.minute)} 用对话设的提醒。"
                    else -> "现在没有用对话设的提醒可以取消。"
                }
                return ReminderHandleResult(
                    handled = true, ok = false, action = ACT_CANCEL, at = null, repeat = REPEAT_NONE, title = p.title,
                    reminderId = -1, cancelled = 0, confirmText = confirm, confirmJa = "みつからなかったよ。",
                    error = "没有找到匹配的提醒", reason = "cancel:not-found",
                )
            }
            var cancelled = 0
            var failed = 0
            var lastErr = ""
            val remain = ArrayList<NlReminderRecord>()
            for (rec in all) {
                if (rec !in targets) {
                    remain.add(rec)
                    continue
                }
                val ok = cancelRecordLocked(app, rec)
                if (ok) cancelled++ else {
                    failed++
                    lastErr = "系统取消失败"
                    remain.add(rec)
                }
            }
            NlReminderStore.save(dir, remain)
            val ok = failed == 0
            val text = if (ok) {
                "已取消 $cancelled 条提醒。"
            } else {
                "已取消 $cancelled 条，另有 $failed 条取消失败：$lastErr"
            }
            ReminderConfig.log("nl: cancel cancelled=$cancelled failed=$failed")
            return ReminderHandleResult(
                handled = true, ok = ok, action = ACT_CANCEL, at = null, repeat = REPEAT_NONE, title = p.title,
                reminderId = -1, cancelled = cancelled, confirmText = text,
                confirmJa = if (ok) "けしたよ。" else "いくつかは、けせなかったわ。",
                error = if (ok) "" else lastErr, reason = if (ok) "cancelled" else "cancel:partial",
            )
        }
    }

    /** 撤销一条记录对应的系统排程（pending 或再排闹钟）。overdue/已不在（pending 找不到）按已取消。 */
    private fun cancelRecordLocked(app: Context, rec: NlReminderRecord): Boolean {
        var ok = true
        if (rec.armAt > 0 || rec.seq < 0) cancelArm(app, rec.id)
        if (rec.seq >= 0) {
            val pending = ReminderStore.load(app).pending.firstOrNull { it.seq == rec.seq }
            val entry = pending ?: PendingOneShot(
                seq = rec.seq, at = rec.at, title = notifTitleOf(rec.action), text = pendingTextOf(rec),
            )
            if (!ReminderScheduler.cancelOneShot(app, entry)) ok = false
        }
        return ok
    }

    // ------------------------------------------------------------------
    // 触发 / 再排 / 取消 / 开机恢复（由 Receiver / BootReceiver / 提醒页调用）
    // ------------------------------------------------------------------

    /** 一次性提醒触发后由 [ReminderReceiver] 调用：非重复 → 删记录；重复 → 算下一次并重排。 */
    fun onOneShotFired(context: Context, seq: Int): Boolean {
        val app = context.applicationContext
        synchronized(lock) {
            return try {
                val dir = app.filesDir
                val records = NlReminderStore.load(dir).records
                val rec = records.firstOrNull { it.seq == seq } ?: return false
                val rest = records.filter { it.id != rec.id }
                if (!rec.isRepeating()) {
                    NlReminderStore.save(dir, rest)
                    return true
                }
                val now = System.currentTimeMillis()
                val next = nextTriggerAfter(
                    rec.repeat, rec.hour, rec.minute, rec.daysOfWeek, rec.monthDay,
                    maxOf(now, rec.at), ZoneId.systemDefault(),
                )
                if (next == null) {
                    NlReminderStore.save(dir, rest)
                    ReminderConfig.log("nl: repeat rule produced no next occurrence id=${rec.id} repeat=${rec.repeat}")
                    return false
                }
                val updated = scheduleNextLocked(app, rec.copy(at = next, seq = -1, armAt = 0L), now)
                NlReminderStore.save(dir, rest + updated)
                true
            } catch (t: Throwable) {
                ReminderConfig.log("nl: onOneShotFired crashed ${t.javaClass.simpleName}: ${t.message}")
                false
            }
        }
    }

    /** 再排闹钟触发：过 7 天窗口后把重复规则重新落成 pending（或再挂一次再排闹钟）。 */
    fun onArmFired(context: Context, recordId: Int) {
        val app = context.applicationContext
        synchronized(lock) {
            try {
                val dir = app.filesDir
                val records = NlReminderStore.load(dir).records
                val rec = records.firstOrNull { it.id == recordId } ?: return
                if (!rec.isRepeating()) return
                val now = System.currentTimeMillis()
                val next = if (rec.at > now) rec.at else nextTriggerAfter(
                    rec.repeat, rec.hour, rec.minute, rec.daysOfWeek, rec.monthDay, maxOf(now, rec.at),
                    ZoneId.systemDefault(),
                ) ?: return
                val updated = scheduleNextLocked(app, rec.copy(at = next, seq = -1, armAt = 0L), now)
                NlReminderStore.save(dir, records.map { if (it.id == updated.id) updated else it })
            } catch (t: Throwable) {
                ReminderConfig.log("nl: onArmFired crashed ${t.javaClass.simpleName}: ${t.message}")
            }
        }
    }

    /** 提醒页 / 外部直接取消了一条 pending：同步删掉对应 NL 记录与再排闹钟（避免重启后被「复活」）。 */
    fun onPendingCancelled(context: Context, seq: Int) {
        val app = context.applicationContext
        synchronized(lock) {
            try {
                val dir = app.filesDir
                val records = NlReminderStore.load(dir).records
                val rec = records.firstOrNull { it.seq == seq } ?: return
                cancelArm(app, rec.id)
                NlReminderStore.save(dir, records.filter { it.id != rec.id })
            } catch (t: Throwable) {
                ReminderConfig.log("nl: onPendingCancelled crashed ${t.javaClass.simpleName}: ${t.message}")
            }
        }
    }

    /** 开机 / 升级 / 改时区 / 权限变化后的自愈：保证每条重复规则都有未来的排程。 */
    fun onBoot(context: Context) {
        val app = context.applicationContext
        synchronized(lock) {
            try {
                val dir = app.filesDir
                val records = NlReminderStore.load(dir).records
                if (records.isEmpty()) return
                val now = System.currentTimeMillis()
                val pending = ReminderStore.load(app).pending
                var changed = false
                val out = ArrayList<NlReminderRecord>()
                for (rec in records) {
                    if (!rec.isRepeating()) {
                        out.add(rec)
                        continue
                    }
                    // 总是按规则 + 当前本地时区重算下一次（改时区后 hour/minute 仍按本地时间生效；
                    // 关机期间错过的就跳过，不补发）。同一时区下结果与 pending 的 at 相同。
                    val next = nextTriggerAfter(
                        rec.repeat, rec.hour, rec.minute, rec.daysOfWeek, rec.monthDay,
                        now, ZoneId.systemDefault(),
                    )
                    if (next == null) {
                        out.add(rec)
                        continue
                    }
                    val hasPending = rec.seq >= 0 && pending.any { it.seq == rec.seq && it.at == next }
                    if (hasPending && next - now <= ReminderConfig.ONESHOT_MAX_AHEAD_MS) {
                        if (rec.at == next) {
                            out.add(rec)
                        } else {
                            out.add(rec.copy(at = next))
                            changed = true
                        }
                        continue
                    }
                    // 旧的 pending / 再排闹钟先撤掉，再按当前时间重排
                    if (rec.seq >= 0) {
                        val old = pending.firstOrNull { it.seq == rec.seq } ?: PendingOneShot(
                            seq = rec.seq, at = rec.at, title = notifTitleOf(rec.action), text = pendingTextOf(rec),
                        )
                        ReminderScheduler.cancelOneShot(app, old)
                    }
                    cancelArm(app, rec.id)
                    val updated = scheduleNextLocked(app, rec.copy(at = next, seq = -1, armAt = 0L), now)
                    out.add(updated)
                    changed = true
                }
                if (changed) NlReminderStore.save(dir, out)
            } catch (t: Throwable) {
                ReminderConfig.log("nl: onBoot crashed ${t.javaClass.simpleName}: ${t.message}")
            }
        }
    }

    /** 按 [rec.at] 的真实距离决定：7 天内排 pending，更远挂再排闹钟。返回更新后的记录。 */
    private fun scheduleNextLocked(app: Context, rec: NlReminderRecord, now: Long): NlReminderRecord {
        val target = rec.at
        if (target - now > ReminderConfig.ONESHOT_MAX_AHEAD_MS) {
            val armAt = target - REARM_DAYS * DAY_MS
            return if (scheduleArm(app, rec.id, armAt)) {
                rec.copy(seq = -1, armAt = armAt)
            } else {
                ReminderConfig.log("nl: rearm failed id=${rec.id} at=$armAt")
                rec.copy(seq = -1, armAt = 0L)
            }
        }
        val title = notifTitleOf(rec.action)
        val text = pendingTextOf(rec)
        return when (val r = ReminderScheduler.scheduleOneShotRecorded(
            app, target, title, text, asAlarmClock = rec.action == ACT_ALARM,
        )) {
            is ScheduleResult.Ok -> rec.copy(seq = r.seq, armAt = 0L)
            is ScheduleResult.Failed -> {
                ReminderConfig.log("nl: re-arm next failed id=${rec.id} code=${r.code} ${r.message}")
                rec.copy(seq = -1, armAt = 0L)
            }
        }
    }

    // ------------------------------------------------------------------
    // 再排闹钟（长周期重复用；≤7 天时永远走 pending，不经过这里）
    // ------------------------------------------------------------------

    private fun armIntent(context: Context, recordId: Int): Intent =
        Intent(context, ReminderReceiver::class.java).apply {
            action = ACTION_NL_ARM
            putExtra(EXTRA_NL_ID, recordId)
        }

    private fun armPendingIntent(context: Context, recordId: Int, flags: Int): PendingIntent? = try {
        PendingIntent.getBroadcast(
            context, REQUEST_BASE_NL_ARM + recordId, armIntent(context, recordId), flags,
        )
    } catch (t: Throwable) {
        ReminderConfig.log("nl: arm PendingIntent 失败 id=$recordId ${t.message}")
        null
    }

    private fun scheduleArm(context: Context, recordId: Int, armAt: Long): Boolean {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return false
        if (!ReminderScheduler.canScheduleExact(context)) return false
        val pi = armPendingIntent(
            context, recordId, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        ) ?: return false
        return try {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, armAt, pi)
            ReminderConfig.log("nl: armed id=$recordId at=$armAt")
            true
        } catch (t: Throwable) {
            ReminderConfig.log("nl: arm 失败 id=$recordId ${t.javaClass.simpleName} ${t.message}")
            false
        }
    }

    private fun cancelArm(context: Context, recordId: Int) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        val pi = armPendingIntent(
            context, recordId, PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
        ) ?: return
        try {
            am?.cancel(pi)
            pi.cancel()
        } catch (t: Throwable) {
            ReminderConfig.log("nl: cancelArm 失败 id=$recordId ${t.message}")
        }
    }

    // ------------------------------------------------------------------
    // 文案
    // ------------------------------------------------------------------

    private fun notifTitleOf(action: String): String =
        if (action == ACT_ALARM) "LiveTTS · 闹钟" else "LiveTTS · 提醒"

    private fun displayTitleOf(title: String, action: String): String =
        title.ifEmpty { if (action == ACT_ALARM) "起床" else "到时间了" }

    private fun repeatSuffixOf(repeat: String, daysOfWeek: List<Int>, monthDay: Int): String = when (repeat) {
        REPEAT_DAILY -> " · 每天"
        REPEAT_WEEKDAYS -> " · 工作日"
        REPEAT_WEEKENDS -> " · 周末"
        REPEAT_WEEKLY -> " · 每周" + daysOfWeek.joinToString("、") { weekdayZh(it) }
        REPEAT_MONTHLY -> " · 每月${monthDay}号"
        else -> ""
    }

    private fun pendingTextOf(title: String, action: String, repeat: String, days: List<Int>, monthDay: Int): String =
        displayTitleOf(title, action) + repeatSuffixOf(repeat, days, monthDay)

    private fun pendingTextOf(rec: NlReminderRecord): String =
        displayTitleOf(rec.title, rec.action) + repeatSuffixOf(rec.repeat, rec.daysOfWeek, rec.monthDay)

    private fun weekdayZh(agentDay: Int): String {
        val js = if (agentDay == 7) 0 else agentDay
        return listOf("周日", "周一", "周二", "周三", "周四", "周五", "周六")[((js % 7) + 7) % 7]
    }

    private fun pad2(n: Int): String = if (n < 10) "0$n" else "$n"
}
