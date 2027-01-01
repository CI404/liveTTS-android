package com.livetts.android.reminder

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import java.time.Instant
import java.time.ZoneId

/** 一次注册的结果。Failed 带 code 是为了让界面能分支出不同话术（DESIGN §8.7） */
sealed class ScheduleResult {
    data class Ok(val triggerAt: Long) : ScheduleResult()
    data class Failed(val code: String, val message: String) : ScheduleResult()
}

/** 一次"和系统对账"的结果（对应鸿蒙的 ReconcileResult） */
data class ReconcileResult(
    /** 系统侧本来就在的条数 */
    val alive: Int,
    /** 本次重新注册的条数 */
    val repaired: Int,
    /** 失败的条数 */
    val failed: Int,
    /** 本次检测到"错过"的条数（只记账，不补发，铁律 7） */
    val missed: Int,
    val firstError: String?
)

/**
 * 调度核心。
 *
 * [nextTriggerAt] 是纯函数（可单测）；[schedule] **就地写回** slot 的注册状态，
 * 调用方负责 [ReminderStore.save]。这样拆是为了让 receiver 能"一次 schedule
 * 顺带得到下一次时间"。
 */
object ReminderScheduler {

    // ---- 身份常量：改这里等于换一套闹钟，老条目会变成孤儿 ----
    const val ACTION_FIRE = "com.livetts.android.action.REMINDER_FIRE"
    const val ACTION_FIRE_ONESHOT = "com.livetts.android.action.REMINDER_FIRE_ONESHOT"
    const val EXTRA_SLOT_KEY = "livetts.slot_key"
    const val EXTRA_TITLE = "livetts.title"
    const val EXTRA_TEXT = "livetts.text"
    const val EXTRA_SEQ = "livetts.oneshot_seq"

    private const val REQUEST_BASE_SLOT = 1000     // 槽位：1000 + id
    private const val REQUEST_BASE_ONESHOT = 2000  // 一次性：2000 + seq
    private const val REQUEST_BASE_OPEN = 3000     // 点通知打开 App

    // ---- lastFireResult 的取值（只这四个，SPEC §8.5） ----
    const val FIRE_FIRED = "fired"
    const val FIRE_NOTIFY_FAILED = "notify_failed"
    const val FIRE_MISSED = "missed"

    // ---- 错误码（我们自定义；Android 本身没有可对用户展示的业务错误码） ----
    const val E_NO_EXACT_PERM = "E_NO_EXACT_PERM"
    const val E_SECURITY = "E_SECURITY"
    const val E_TOO_FAR = "E_TOO_FAR"
    const val E_TOO_SOON = "E_TOO_SOON"
    const val E_UNKNOWN = "E_UNKNOWN"

    fun requestCodeOf(slot: ReminderSlot): Int = REQUEST_BASE_SLOT + slot.id

    /** 一次性提醒的 requestCode。取模是防止序号无限增长后溢出；撞号会覆盖上一条（可接受） */
    fun requestCodeForOneShot(seq: Int): Int = REQUEST_BASE_ONESHOT + (seq % 1000)

    /**
     * 闹钟的"身份证"。
     *
     * PendingIntent 的比较用的是 Intent.filterEquals（action/data/type/class/categories）
     * + requestCode，**不比较 extras**。所以：
     *  - 显式组件（不用隐式 action 广播，Android 8+ 后台隐式广播受限）
     *  - action 与 requestCode 一起决定身份，不能重复
     */
    fun fireIntent(context: Context, slot: ReminderSlot): Intent =
        Intent(context, ReminderReceiver::class.java).apply {
            action = ACTION_FIRE
            // 只放 key：内容在触发时重新从 json 读，保证是用户最后确认的那句（DESIGN §8.6）
            putExtra(EXTRA_SLOT_KEY, slot.key)
        }

    /** 创建/更新闹钟用的 PendingIntent */
    fun firePendingIntent(context: Context, slot: ReminderSlot): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            requestCodeOf(slot),
            fireIntent(context, slot),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    /**
     * 探测：系统里还有没有这个 PendingIntent。
     *
     * FLAG_NO_CREATE 的语义是"不存在就返回 null，绝不创建" —— 这正是我们要的只读探测。
     * API 31+ 要求所有 PendingIntent 调用都显式给可变性 flag，组合 NO_CREATE 时同样要带
     * FLAG_IMMUTABLE，漏了会抛异常。
     */
    fun probe(context: Context, slot: ReminderSlot): PendingIntent? =
        PendingIntent.getBroadcast(
            context,
            requestCodeOf(slot),
            fireIntent(context, slot),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )

    /**
     * 精确闹钟能力是否可用。
     *
     * Android 12(31) 起才有这个权限概念；两条权限路径（USE_EXACT_ALARM /
     * SCHEDULE_EXACT_ALARM）共用这一个判断，不要在两处写不同的逻辑。
     * 必须每次真调，不能缓存 —— 用户随时能在设置里改。
     */
    fun canScheduleExact(context: Context): Boolean {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            am.canScheduleExactAlarms()
        } else {
            true
        }
    }

    /**
     * 算出"下一次该响的时刻"（epoch 毫秒）。纯函数，可直接单测（DESIGN §6.2 有 12 条用例）。
     *
     * 关键点：
     *  1. 用 LocalDate.atTime().atZone() 而不是 Calendar.set(HOUR_OF_DAY) —— atZone 按
     *     **目标日期当天**的时区规则解析，夏令时切换日才是对的；
     *  2. 只顺延一天，不用 while：今天的候选不在将来 ⇒ 明天的同一本地时间必然在将来；
     *  3. "正好等于 now"也算已过 —— 否则用户设完会立刻响一声。
     */
    fun nextTriggerAt(
        slot: ReminderSlot,
        nowMillis: Long,
        zone: ZoneId = ZoneId.systemDefault()
    ): Long {
        val now = Instant.ofEpochMilli(nowMillis)
        val today = now.atZone(zone).toLocalDate()
        var candidate = today.atTime(slot.hour, slot.minute).atZone(zone)
        if (!candidate.toInstant().isAfter(now)) {
            candidate = today.plusDays(1).atTime(slot.hour, slot.minute).atZone(zone)
        }
        return candidate.toInstant().toEpochMilli()
    }

    /**
     * 一条待触发提醒（一次性或重复）的下一次触发时刻（epoch ms）。纯函数，可单测。
     *
     *  - none：固定 `at`，已过返回 null（过期一次性，不补发）；
     *  - 重复：严格晚于 [nowMillis] 的下一次（错过多次只补下一次，不连响），
     *    钟面时间用条目里存的 hour/minute（时区变化后仍按本地钟点响），
     *    算法与槽位 [nextTriggerAt] 同一套 `LocalDate.atTime().atZone(zone)`（RC03 时区修复）。
     */
    fun nextTriggerAt(
        entry: PendingOneShot,
        nowMillis: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Long? = ReminderRepeat.nextTriggerAt(entry, nowMillis, zone)

    /**
     * 注册一个槽位的下一次提醒。
     *
     * **就地写回** slot 的 enabled / registered / nextTriggerAt / lastError —— 调用方负责
     * [ReminderStore.save]。
     *
     * 幂等：同一个 PendingIntent 再设一次会覆盖旧条目（官方保证 "the previous alarm
     * will first be canceled"），所以改时间、开机恢复都直接调它，不需要先 cancel。
     */
    fun schedule(
        context: Context,
        slot: ReminderSlot,
        nowMillis: Long = System.currentTimeMillis()
    ): ScheduleResult {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            ?: return ScheduleResult.Failed(E_UNKNOWN, "拿不到 AlarmManager")

        if (!canScheduleExact(context)) {
            slot.registered = false
            slot.nextTriggerAt = 0L
            slot.enabled = false
            slot.lastError = "$E_NO_EXACT_PERM: 系统还没允许本应用设置精确闹钟"
            return ScheduleResult.Failed(E_NO_EXACT_PERM, "系统还没允许本应用设置精确闹钟")
        }

        val triggerAt = nextTriggerAt(slot, nowMillis)
        val pi = try {
            firePendingIntent(context, slot)
        } catch (t: Throwable) {
            slot.registered = false
            slot.enabled = false
            slot.lastError = "$E_UNKNOWN: 创建 PendingIntent 失败 ${t.message}"
            return ScheduleResult.Failed(E_UNKNOWN, "创建 PendingIntent 失败：${t.message}")
        }

        return try {
            if (slot.effectiveAlarmClockMode) {
                // setAlarmClock：用户可见的闹钟，系统永不推迟送达时间，Doze 下照常触发。
                // 代价是状态栏闹钟图标 + 可以打断勿扰（lead 决策 ②：只有用户显式勾选才走这里）。
                am.setAlarmClock(
                    AlarmManager.AlarmClockInfo(triggerAt, showIntent(context, slot)),
                    pi
                )
            } else {
                // setExactAndAllowWhileIdle：精确，Doze 下仍触发，但受"每 app 每 9 分钟一次"节流。
                // 每天一次的槽位完全不受影响（DESIGN §5.1）。
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            }
            slot.enabled = true
            slot.registered = true
            slot.nextTriggerAt = triggerAt
            slot.lastError = ""
            ScheduleResult.Ok(triggerAt)
        } catch (se: SecurityException) {
            // 权限可能在 canScheduleExactAlarms() 之后被撤销，或个别 ROM 行为不一致。
            // 失败 ⇒ 系统里没有 ⇒ 开关必须是关的（铁律 1）。
            slot.enabled = false
            slot.registered = false
            slot.nextTriggerAt = 0L
            slot.lastError = "$E_SECURITY: ${se.message}"
            ScheduleResult.Failed(E_SECURITY, se.message ?: "SecurityException")
        } catch (t: Throwable) {
            // 兜底：少数 ROM 在权限异常时抛的是 IllegalStateException/IllegalArgumentException
            // 而不是 SecurityException。无论哪种，结论都一样：系统里没有 ⇒ 开关必须是关的。
            slot.enabled = false
            slot.registered = false
            slot.nextTriggerAt = 0L
            slot.lastError = "$E_UNKNOWN: ${t.javaClass.simpleName} ${t.message}"
            ScheduleResult.Failed(E_UNKNOWN, "${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /**
     * 取消一个槽位。
     *
     * **必须做两件事**，只做第一件会让"已注册/未注册"的判定全部失真：
     *  1. alarmManager.cancel(pi) —— 让闹钟不响；
     *  2. pi.cancel() —— 销毁系统里的 PendingIntent 记录，否则 FLAG_NO_CREATE 探测永远返回非空。
     * 这是 Android 侧最容易漏的一行（DESIGN §2.5）。
     */
    fun cancel(context: Context, slot: ReminderSlot) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        val pi = probe(context, slot)
        if (pi != null) {
            am?.cancel(pi)
            pi.cancel()
        }
        slot.enabled = false
        slot.registered = false
        slot.nextTriggerAt = 0L
    }

    /**
     * 和系统对账：把 desired=true 的槽位全部重排一次。
     *
     * Android 版比鸿蒙简单得多：没有 getAllValidReminders() 可查，但重排本身是幂等的
     * （同 PendingIntent 覆盖），所以"全部重排"就是最可靠的对账手段。
     *
     * 失败处理与鸿蒙一致：**不抛异常**，把第一个错误带回去显示；失败的槽位 enabled 一律 false。
     */
    fun rescheduleAll(
        context: Context,
        nowMillis: Long = System.currentTimeMillis()
    ): ReconcileResult {
        val loaded = ReminderStore.load(context)
        val slots = loaded.slots

        var alive = 0
        var repaired = 0
        var failed = 0
        var missed = 0
        var firstError: String? = loaded.error

        for (slot in slots) {
            if (!slot.desired) {
                // 用户关掉的：顺手清掉可能的残留（残留会让探测失真）
                if (probe(context, slot) != null) {
                    cancel(context, slot)
                } else {
                    slot.enabled = false
                    slot.registered = false
                    slot.nextTriggerAt = 0L
                }
                continue
            }

            // ---- 第 0 步：先判"有没有错过"，必须在覆盖 nextTriggerAt 之前做（SPEC §7.1/§8.6）----
            // 顺序反了就永远检测不到：旧的 nextTriggerAt 是唯一证据。
            if (markMissedIfNeeded(slot, nowMillis)) missed++

            // "本来就在" = 本地记账是已注册 **且** 探测非空（DESIGN §8.2 最后一行）
            val existed = slot.registered && probe(context, slot) != null
            when (val r = schedule(context, slot, nowMillis)) {
                is ScheduleResult.Ok -> if (existed) alive++ else repaired++
                is ScheduleResult.Failed -> {
                    failed++
                    if (firstError == null) firstError = "${r.code}: ${r.message}"
                    slot.enabled = false   // 铁律 1
                }
            }
        }

        val saveErr = ReminderStore.save(context, slots)
        if (saveErr != null && firstError == null) firstError = saveErr

        return ReconcileResult(alive, repaired, failed, missed, firstError)
    }

    /**
     * 判定并记录"这次错过了"。返回 true = 本次新发现的错过。
     *
     * 只记账，**绝不补发**（铁律 7：半夜补一句「早上好」比不补更糟）。
     * 界面下次打开时读 `lastFireResult == "missed"`，在状态行说一句就清掉。
     *
     * 四个前置判断缺一不可，特别是第 4 条：Doze 下闹钟晚到 9 分钟时，
     * receiver 已经写了 lastFireAt >= nextTriggerAt，这时不能误判成错过。
     */
    internal fun markMissedIfNeeded(slot: ReminderSlot, nowMillis: Long): Boolean {
        if (!slot.desired) return false
        if (slot.nextTriggerAt == 0L) return false
        if (slot.nextTriggerAt + ReminderConfig.MISSED_GRACE_MS > nowMillis) return false
        if (slot.lastFireAt >= slot.nextTriggerAt) return false

        slot.lastFireResult = FIRE_MISSED
        // 以"计划时刻"记账，界面才能说"上次 07:30"而不是"上次 23:41"
        slot.lastFireAt = slot.nextTriggerAt
        ReminderConfig.log("检测到错过：${slot.key} 计划 ${slot.nextTriggerAt} 未触发")
        return true
    }

    /** 点通知打开 App 的 PendingIntent；没注入 MainActivity 时返回 null（不崩） */
    fun openPendingIntent(context: Context, slotKey: String, requestCode: Int): PendingIntent? {
        val cls = ReminderConfig.mainActivityClass ?: return null
        val i = Intent(context, cls).apply {
            action = Intent.ACTION_MAIN
            addCategory(Intent.CATEGORY_LAUNCHER)
            // CLEAR_TOP + SINGLE_TOP：App 在后台时复用同一实例，
            // 避免点过三个槽位就叠出三个 MainActivity（DESIGN §4.5）
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(EXTRA_SLOT_KEY, slotKey)
            putExtra("livetts.from_reminder", true)   // 让首页知道"要念这句"
        }
        return try {
            PendingIntent.getActivity(
                context,
                requestCode,
                i,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        } catch (t: Throwable) {
            ReminderConfig.log("创建打开 App 的 PendingIntent 失败：${t.message}")
            null
        }
    }

    /** setAlarmClock 需要的 showIntent（用户点状态栏闹钟图标时打开哪里） */
    private fun showIntent(context: Context, slot: ReminderSlot): PendingIntent? =
        openPendingIntent(context, slot.key, REQUEST_BASE_OPEN + slot.id)

    /**
     * 一次性提醒（"10 分钟后提醒我喝水"）。
     *
     * 与槽位链的区别：不落盘、不重排、不参与对账。丢了就丢了（用户再说一次即可）。
     * 通知 id 由调用方给（2000+ 段），避免覆盖槽位通知。
     *
     * **范围校验是本方法的重点**（lead 决策 ①）：最远 7 天、最近 5 秒。
     * 超限返回 E_TOO_FAR / E_TOO_SOON 让调用方如实告诉用户，
     * **绝不静默截断** —— 截断等于用户以为设上了、时间被偷偷改过，是另一种假成功。
     */
    /**
     * 排一条一次性提醒**并记账**（用户报"设了看不到也取消不了"的修复）。
     *
     * 与 [scheduleOneShot] 的区别：分配单调递增的 seq、成功后写进 `reminders.json` 的
     * `pending` 数组 —— 提醒页因此能列出并取消它，开机后也能重排。
     */
    fun scheduleOneShotRecorded(
        context: Context,
        triggerAtMillis: Long,
        title: String,
        text: String,
        asAlarmClock: Boolean = false,
    ): ScheduleResult {
        val seq = ReminderStore.allocateSeq(context)
        val requestCode = requestCodeForOneShot(seq)
        val r = scheduleOneShot(
            context, requestCode, triggerAtMillis, title, text,
            asAlarmClock = asAlarmClock, seq = seq,
        )
        if (r is ScheduleResult.Ok) {
            val err = ReminderStore.addPending(
                context, PendingOneShot(seq, triggerAtMillis, title, text, asAlarmClock = asAlarmClock),
            )
            if (err != null) {
                ReminderConfig.log("一次性提醒排上了但没记账：$err（界面看不到，重启会丢）")
            } else {
                ReminderConfig.log("一次性提醒已排定并记账：seq=$seq at=$triggerAtMillis \"$text\"")
            }
        }
        return r
    }

    /**
     * P2：排一条**重复提醒**并记账（每天/每周X/工作日/周末/每月X日）。
     *
     * 与一次性 [scheduleOneShotRecorded] 的区别：
     *  - 首次触发由 [ReminderRepeat.nextAt] 从 `nowMillis` 起算（严格晚于现在），
     *    **不受一次性 7 天上限约束**（重复提醒每次触发后只排下一次，永远落在近期，与槽位同理）；
     *  - 写进 `pending` 的条目带 repeat/daysOfWeek/monthDay/hour/minute，触发后由 Receiver 续排。
     *
     * 返回 Ok(首次触发时刻) 或 Failed（规则无法计算 / 精确闹钟权限 / 系统异常）。
     */
    fun scheduleRepeatingRecorded(
        context: Context,
        repeat: String,
        hour: Int,
        minute: Int,
        daysOfWeek: List<Int> = emptyList(),
        monthDay: Int = 0,
        title: String,
        text: String,
        asAlarmClock: Boolean = false,
        nowMillis: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): ScheduleResult {
        val r = ReminderRepeat.normalize(repeat)
        if (r == ReminderRepeat.NONE) {
            return ScheduleResult.Failed(E_UNKNOWN, "重复规则为空（应使用一次性提醒）")
        }
        val days = if (r == ReminderRepeat.WEEKLY) ReminderRepeat.normalizeDays(daysOfWeek) else emptyList()
        val md = if (r == ReminderRepeat.MONTHLY) monthDay else 0
        if (r == ReminderRepeat.WEEKLY && days.isEmpty()) {
            return ScheduleResult.Failed(E_UNKNOWN, "每周重复需要至少选一个星期（例如每周一）")
        }
        if (r == ReminderRepeat.MONTHLY && md !in 1..31) {
            return ScheduleResult.Failed(E_UNKNOWN, "每月重复需要 1–31 之间的日期（例如每月 15 日）")
        }
        val first = ReminderRepeat.nextAt(r, hour, minute, days, md, nowMillis, zone)
            ?: return ScheduleResult.Failed(E_UNKNOWN, "重复规则算不出下一次触发时间")

        val seq = ReminderStore.allocateSeq(context)
        val res = setAlarm(
            context, requestCodeForOneShot(seq), first, title, text, asAlarmClock, seq,
        )
        if (res is ScheduleResult.Ok) {
            val entry = PendingOneShot(
                seq = seq, at = first, title = title, text = text,
                repeat = r, daysOfWeek = days, monthDay = md,
                hour = hour, minute = minute, asAlarmClock = asAlarmClock,
            )
            val err = ReminderStore.addPending(context, entry)
            if (err != null) {
                ReminderConfig.log("重复提醒排上了但没记账：$err（界面看不到，重启会丢）")
            } else {
                ReminderConfig.log("重复提醒已排定并记账：seq=$seq repeat=$r at=$first \"$text\"")
            }
        }
        return res
    }

    /**
     * 修改一条 pending 的重复类型（提醒页编辑用；保持同一 seq / requestCode）。
     *
     * 先算新规则（[ReminderRepeat.retarget]），算不出/排不上都不改盘、不取消旧闹钟；
     * 成功才把新条目写回 pending。返回 Ok(下一次触发时刻) 或 Failed。
     */
    fun updatePendingRepeat(
        context: Context,
        entry: PendingOneShot,
        newRepeat: String,
        nowMillis: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): ScheduleResult {
        val updated = ReminderRepeat.retarget(entry, newRepeat, nowMillis, zone)
            ?: return ScheduleResult.Failed(E_UNKNOWN, "这个提醒已经过期，或重复规则算不出下一次时间")
        val res = setAlarm(
            context, requestCodeForOneShot(updated.seq), updated.at,
            updated.title, updated.text, updated.asAlarmClock, updated.seq,
        )
        if (res is ScheduleResult.Ok) {
            val err = ReminderStore.addPending(context, updated)
            if (err != null) {
                ReminderConfig.log("重复规则已改但没写盘：$err（重启会丢这次修改）")
                return ScheduleResult.Failed(E_UNKNOWN, "已排定新时间但保存失败：$err")
            }
            ReminderConfig.log(
                "重复规则已更新：seq=${updated.seq} repeat=${updated.repeatType} at=${updated.at}",
            )
        }
        return res
    }

    /** [healPending] 的结果。 */
    data class PendingHealResult(
        /** 本次重新排进系统的条数（一次性未来条目 + 重复条目） */
        val rescheduled: Int = 0,
        val failed: Int = 0,
        /** 已过期的一次性条目（保留在列表里显示，由用户取消；不补发） */
        val expired: Int = 0,
    )

    /**
     * 开机 / 时区变化 / 提醒页打开时，把 `pending` 里的条目重新对账到 AlarmManager：
     *  - 重复提醒：按当前时区重算下一次（严格晚于 now），更新 `at` 后重排（错过的多次只补下一次）；
     *  - 一次性且未来：按原 `at` 重排（保持同一 seq，身份不变）；
     *  - 一次性且已过：只计数，不重排、不补发（界面显示"已过期"，用户可取消）。
     *
     * 不抛异常（单条失败只记日志/计数，不影响其它条目）。
     */
    fun healPending(
        context: Context,
        nowMillis: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): PendingHealResult {
        val loaded = ReminderStore.load(context)
        var ok = 0
        var failed = 0
        var expired = 0
        for (p in loaded.pending) {
            try {
                if (p.isRepeating) {
                    val next = ReminderRepeat.nextTriggerAt(p, nowMillis, zone)
                    if (next == null) {
                        failed++
                        continue
                    }
                    val updated = p.copy(at = next)
                    if (rescheduleOneShot(context, updated)) {
                        ReminderStore.addPending(context, updated)
                        ok++
                    } else {
                        failed++
                    }
                } else if (p.at > nowMillis) {
                    if (rescheduleOneShot(context, p)) ok++ else failed++
                } else {
                    expired++
                }
            } catch (t: Throwable) {
                failed++
                ReminderConfig.log("重排 pending seq=${p.seq} 异常：${t.javaClass.simpleName} ${t.message}")
            }
        }
        return PendingHealResult(ok, failed, expired)
    }

    /** 取消一条一次性提醒（PendingIntent 用同一个 requestCode 撤销）并删除记账。 */
    fun cancelOneShot(context: Context, entry: PendingOneShot): Boolean {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        val req = requestCodeForOneShot(entry.seq)
        return try {
            val i = Intent(context, ReminderReceiver::class.java).apply {
                action = ACTION_FIRE_ONESHOT
                putExtra(EXTRA_TITLE, entry.title)
                putExtra(EXTRA_TEXT, entry.text)
                putExtra(EXTRA_SEQ, entry.seq)
            }
            val pi = PendingIntent.getBroadcast(
                context, req, i,
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
            )
            val cancelled = pi != null
            pi?.cancel()
            am?.cancel(if (pi != null) pi else PendingIntent.getBroadcast(
                context, req, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            ))
            ReminderStore.removePending(context, entry.seq)
            ReminderConfig.log(
                "取消一次性提醒 seq=${entry.seq} at=${entry.at} pendingIntentExists=$cancelled",
            )
            true
        } catch (t: Throwable) {
            ReminderConfig.log("取消一次性提醒失败 seq=${entry.seq}: ${t.javaClass.simpleName} ${t.message}")
            false
        }
    }

    /** 开机/升级后重排未来的一次性提醒（保持同一个 seq，身份不变）。 */
    fun rescheduleOneShot(context: Context, entry: PendingOneShot): Boolean {
        val r = setAlarm(
            context,
            requestCodeForOneShot(entry.seq),
            entry.at,
            entry.title,
            entry.text,
            entry.asAlarmClock,
            entry.seq,
        )
        return when (r) {
            is ScheduleResult.Ok -> {
                ReminderConfig.log("重排一次性提醒 seq=${entry.seq} at=${entry.at} 成功")
                true
            }
            is ScheduleResult.Failed -> {
                ReminderConfig.log("重排一次性提醒 seq=${entry.seq} 失败：${r.code} ${r.message}")
                false
            }
        }
    }

    /**
     * 底层：把一条 pending 排进 AlarmManager（不做 7 天/最小提前量校验 —— 那是一次性提醒的产品规则）。
     *
     * 关键：Intent 里必须带 EXTRA_SEQ（seq >= 0 时）。此前只在 cancel 的 Intent 里带，
     * 触发时 `handleOneShot` 永远读到 -1 → `pending` 条目触发后不会被移除（列表里一直挂着）。
     * PendingIntent 身份只看 action+requestCode（不看 extras），所以补这个 extra 不影响取消/覆盖。
     */
    private fun setAlarm(
        context: Context,
        requestCode: Int,
        triggerAtMillis: Long,
        title: String,
        text: String,
        asAlarmClock: Boolean,
        seq: Int,
    ): ScheduleResult {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            ?: return ScheduleResult.Failed(E_UNKNOWN, "拿不到 AlarmManager")
        if (!canScheduleExact(context)) {
            return ScheduleResult.Failed(E_NO_EXACT_PERM, "系统还没允许本应用设置精确闹钟")
        }
        val i = Intent(context, ReminderReceiver::class.java).apply {
            action = ACTION_FIRE_ONESHOT
            putExtra(EXTRA_TITLE, title)
            putExtra(EXTRA_TEXT, text)
            if (seq >= 0) putExtra(EXTRA_SEQ, seq)
        }
        return try {
            val pi = PendingIntent.getBroadcast(
                context,
                requestCode,
                i,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            if (asAlarmClock) {
                am.setAlarmClock(AlarmManager.AlarmClockInfo(triggerAtMillis, null), pi)
            } else {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pi)
            }
            ScheduleResult.Ok(triggerAtMillis)
        } catch (se: SecurityException) {
            ScheduleResult.Failed(E_SECURITY, se.message ?: "SecurityException")
        } catch (t: Throwable) {
            ScheduleResult.Failed(E_UNKNOWN, "设置一次性提醒失败：${t.message}")
        }
    }

    fun scheduleOneShot(
        context: Context,
        requestCode: Int,
        triggerAtMillis: Long,
        title: String,
        text: String,
        asAlarmClock: Boolean = false,
        nowMillis: Long = System.currentTimeMillis(),
        /** 一次性序号（写进 Intent，触发时删 pending 条目）；-1 = 不记账的旧调用点 */
        seq: Int = -1,
    ): ScheduleResult {
        if (triggerAtMillis - nowMillis > ReminderConfig.ONESHOT_MAX_AHEAD_MS) {
            return ScheduleResult.Failed(
                E_TOO_FAR,
                "最远只能设到 7 天内（${ReminderConfig.ONESHOT_MAX_AHEAD_MS / 86_400_000L} 天）"
            )
        }
        if (triggerAtMillis - nowMillis < ReminderConfig.ONESHOT_MIN_AHEAD_MS) {
            return ScheduleResult.Failed(E_TOO_SOON, "这个时间已经过去（或太近）了")
        }
        return setAlarm(context, requestCode, triggerAtMillis, title, text, asAlarmClock, seq)
    }
}
