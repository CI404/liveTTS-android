package com.livetts.android.reminder

import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * 提醒重复类型（P2 对齐鸿蒙 NLReminder.ets）。
 *
 * 重复类型与鸿蒙逐字一致：`none`（一次性）/`daily`/`weekly`/`weekdays`/`weekends`/`monthly`。
 * 星期编号用 ISO：1=周一 … 7=周日（鸿蒙 `daysOfWeek` 的 agent 编号）。
 *
 * 纯 Kotlin、无 Android 依赖：时间计算全部走注入的 [ZoneId]，可 JVM 单测。
 * 所有"下一次触发"计算都用 `LocalDate.atTime(h,m).atZone(zone)`（与 [ReminderScheduler.nextTriggerAt]
 * 的槽位算法同一套 RC03 时区修复）：
 *  - 夏令时 spring-forward 不存在的本地时刻由 java.time 顺延（如 02:30 → 03:30），不崩；
 *  - fall-back 重复的本地时刻取较早偏移（只响一次，下一次是次日）；
 *  - 跨月/跨年/闰年 2 月 29 日按日历规则；
 *  - 每月 N 日（N=29/30/31）在没有该日的月份**跳过**（与鸿蒙 NLReminder 的 probe.getDate() !== mday 一致），
 *    例如"每月 31 日"在 2/4/6/9/11 月不响，不会挪到月末也不会崩。
 */
object ReminderRepeat {

    const val NONE = "none"
    const val DAILY = "daily"
    const val WEEKLY = "weekly"
    const val WEEKDAYS = "weekdays"
    const val WEEKENDS = "weekends"
    const val MONTHLY = "monthly"

    /** 固定顺序（UI 编辑按此顺序展示）。 */
    val ALL: List<String> = listOf(NONE, DAILY, WEEKLY, WEEKDAYS, WEEKENDS, MONTHLY)

    /** 未知/空/非字符串 → none（不崩、不丢提醒：退回一次性）。 */
    fun normalize(raw: String?): String {
        val s = raw?.trim()?.lowercase() ?: return NONE
        return if (s in ALL) s else NONE
    }

    /** 星期归一：0 视为周日（7），非法值丢弃，去重升序。 */
    fun normalizeDays(days: List<Int>): List<Int> =
        days.map { if (it == 0) 7 else it }.filter { it in 1..7 }.distinct().sorted()

    /** 某重复类型实际匹配的星期集合（ISO 1..7）。weekly 用 daysOfWeek；weekdays/weekends 固定。 */
    fun daysOf(repeat: String, daysOfWeek: List<Int>): Set<Int> = when (normalize(repeat)) {
        WEEKDAYS -> setOf(1, 2, 3, 4, 5)
        WEEKENDS -> setOf(6, 7)
        WEEKLY -> normalizeDays(daysOfWeek).toSet()
        else -> emptySet()
    }

    fun dayZh(d: Int): String = when (d) {
        1 -> "一"; 2 -> "二"; 3 -> "三"; 4 -> "四"; 5 -> "五"; 6 -> "六"; 7 -> "日"; else -> "?"
    }

    /** 中文展示：仅一次 / 每天 / 每周一、三 / 工作日（周一至周五）/ 周末（周六、周日）/ 每月 15 日。 */
    fun labelZh(repeat: String, daysOfWeek: List<Int> = emptyList(), monthDay: Int = 0): String =
        when (normalize(repeat)) {
            DAILY -> "每天"
            WEEKLY -> {
                val d = normalizeDays(daysOfWeek)
                if (d.isEmpty()) "每周（未选星期）" else "每周" + d.joinToString("、") { dayZh(it) }
            }
            WEEKDAYS -> "工作日（周一至周五）"
            WEEKENDS -> "周末（周六、周日）"
            MONTHLY -> if (monthDay in 1..31) "每月 $monthDay 日" else "每月（日期未设置）"
            else -> "仅一次"
        }

    /**
     * 日语展示（**全假名**：端侧 G2P 会丢掉阿拉伯数字，与 TimeParser.labelJa 同一纪律）。
     * 与鸿蒙 NLReminder.nlRepeatJaPrefix 对齐：まいにち / へいじつ / しゅうまつ / まいしゅう かようび / まいつき にじゅうにち。
     */
    fun labelJa(repeat: String, daysOfWeek: List<Int> = emptyList(), monthDay: Int = 0): String =
        when (normalize(repeat)) {
            DAILY -> "まいにち"
            WEEKDAYS -> "へいじつ"
            WEEKENDS -> "しゅうまつ"
            WEEKLY -> {
                val d = normalizeDays(daysOfWeek)
                if (d.isEmpty()) "まいしゅう" else "まいしゅう " + d.joinToString("と") { dayJa(it) } + "ようび"
            }
            MONTHLY -> if (monthDay in 1..31) "まいつき " + jaNumber(monthDay) + "にち" else "まいつき"
            else -> ""
        }

    private fun dayJa(d: Int): String = when (d) {
        1 -> "げつ"; 2 -> "か"; 3 -> "すい"; 4 -> "もく"; 5 -> "きん"; 6 -> "ど"; 7 -> "にち"; else -> ""
    }

    /** 1..31 的假名读法（给日语气泡用；G2P 丢数字）。 */
    internal fun jaNumber(n: Int): String {
        val one = arrayOf(
            "ゼロ", "いち", "に", "さん", "よん", "ご", "ろく", "なな", "はち", "きゅう",
        )
        if (n !in 0..99) return ""
        if (n < 10) return one[n]
        if (n == 10) return "じゅう"
        val tens = n / 10
        val ones = n % 10
        val head = if (tens == 1) "じゅう" else one[tens] + "じゅう"
        return if (ones == 0) head else head + one[ones]
    }

    // ------------------------------------------------------------------
    // 自然语言 → 重复规则（对齐鸿蒙 NLReminder.nlMatchRepeat 的匹配顺序与写法）
    // ------------------------------------------------------------------

    data class Parsed(
        val repeat: String,
        val daysOfWeek: List<Int> = emptyList(),
        val monthDay: Int = 0,
        /** 命中的原文片段（供诊断/日志；不记用户原文全文） */
        val matched: String = "",
        val rangeStart: Int = -1,
        val rangeEnd: Int = -1,
        /** 时段提示：每早/每晨→早上，每晚→晚上（仅中文 daily 有） */
        val periodHint: String = "",
    )

    /**
     * 从用户原话里解析重复规则；没有重复词返回 null（= 一次性，调用方走原逻辑）。
     *
     * 匹配顺序与鸿蒙一致：中文每周 → 日文平日/毎週X/毎週末 → 中文工作日/周末 → 每月N号/日 → 每天/毎日。
     * 只认"有明确时间点"的重复说法由调用方保证（TimeParser 解析不出时刻时仍会追问「几点？」）。
     */
    fun parse(text: String): Parsed? {
        if (text.isEmpty()) return null

        // 1) 中文「每周一 / 每周一三五 / 每星期天 / 每礼拜三」
        Regex("每(?:个)?(?:周|星期|礼拜)([一二三四五六日天1-7]{1,7})").find(text)?.let { m ->
            val days = ArrayList<Int>()
            for (ch in m.groupValues[1]) {
                val d = when (ch) {
                    '一', '1' -> 1
                    '二', '2' -> 2
                    '三', '3' -> 3
                    '四', '4' -> 4
                    '五', '5' -> 5
                    '六', '6' -> 6
                    '日', '天', '7' -> 7
                    else -> 0
                }
                if (d in 1..7 && d !in days) days += d
            }
            if (days.isNotEmpty()) return parsed(WEEKLY, days.sorted(), 0, m)
        }

        // 2) 日文「毎週平日 / 毎平日」「毎週月曜日」「毎週末」
        Regex("毎週平日|毎平日").find(text)?.let { m ->
            return parsed(WEEKDAYS, listOf(1, 2, 3, 4, 5), 0, m)
        }
        Regex("毎週\\s*(月|火|水|木|金|土|日)曜日?").find(text)?.let { m ->
            val d = when (m.groupValues[1]) {
                "月" -> 1; "火" -> 2; "水" -> 3; "木" -> 4; "金" -> 5; "土" -> 6; else -> 7
            }
            return parsed(WEEKLY, listOf(d), 0, m)
        }
        Regex("毎週末").find(text)?.let { m -> return parsed(WEEKENDS, listOf(6, 7), 0, m) }

        // 3) 中文「每个工作日 / 工作日」「每个周末」
        Regex("每(?:个)?工作日|工作日").find(text)?.let { m ->
            return parsed(WEEKDAYS, listOf(1, 2, 3, 4, 5), 0, m)
        }
        Regex("每(?:个)?周末").find(text)?.let { m -> return parsed(WEEKENDS, listOf(6, 7), 0, m) }

        // 4) 每月 N 号 / 毎月 N 日（中文数字 1..31 或阿拉伯数字）
        Regex("每(?:个)?月\\s*([0-9]{1,2}|[〇零一二两三四五六七八九十]{1,3})\\s*[号日]").find(text)?.let { m ->
            val day = cnNumber(m.groupValues[1])
            if (day != null && day in 1..31) return parsed(MONTHLY, emptyList(), day, m)
        }
        Regex("毎月\\s*([0-9]{1,2}|[一二三四五六七八九十]{1,3})\\s*日").find(text)?.let { m ->
            val day = cnNumber(m.groupValues[1])
            if (day != null && day in 1..31) return parsed(MONTHLY, emptyList(), day, m)
        }

        // 5) 每天 / 每日 / 天天 / 每早 / 每晨 / 每晚；毎日 / 毎朝 / 毎晩 / 毎夕
        Regex("每(?:一)?天|每日|天天|每早|每晨|每晚").find(text)?.let { m ->
            val hint = when (m.value) {
                "每早", "每晨" -> "早上"
                "每晚" -> "晚上"
                else -> ""
            }
            val p = parsed(DAILY, listOf(1, 2, 3, 4, 5, 6, 7), 0, m)
            return p.copy(periodHint = hint)
        }
        Regex("毎日|毎朝|毎晩|毎夕").find(text)?.let { m ->
            val hint = when (m.value) {
                "毎朝" -> "早上"
                "毎晩" -> "晚上"
                "毎夕" -> "傍晚"
                else -> ""
            }
            val p = parsed(DAILY, listOf(1, 2, 3, 4, 5, 6, 7), 0, m)
            return p.copy(periodHint = hint)
        }
        return null
    }

    private fun parsed(repeat: String, days: List<Int>, monthDay: Int, m: MatchResult): Parsed =
        Parsed(
            repeat = repeat,
            daysOfWeek = days,
            monthDay = monthDay,
            matched = m.value,
            rangeStart = m.range.first,
            rangeEnd = m.range.last + 1,
        )

    /** 把命中的重复词从原话里去掉（例如喂给 TimeParser 前清理；保留其余文字）。 */
    fun stripRepeat(text: String, p: Parsed?): String {
        if (p == null || p.rangeStart < 0 || p.rangeEnd <= p.rangeStart || p.rangeEnd > text.length) return text
        return (text.substring(0, p.rangeStart) + text.substring(p.rangeEnd)).trim()
    }

    /** 阿拉伯数字或中文数字（一..三十一）→ Int；非法返回 null。 */
    internal fun cnNumber(raw: String): Int? {
        val s = raw.trim()
        if (s.isEmpty()) return null
        if (s.all { it in '0'..'9' }) return s.toIntOrNull()
        val digits = mapOf(
            '〇' to 0, '零' to 0, '一' to 1, '二' to 2, '两' to 2, '三' to 3, '四' to 4,
            '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9,
        )
        if ('十' in s) {
            val parts = s.split('十')
            if (parts.size != 2) return null
            val tens = if (parts[0].isEmpty()) 1 else digits[parts[0][0]] ?: return null
            val ones = if (parts[1].isEmpty()) 0 else digits[parts[1][0]] ?: return null
            return tens * 10 + ones
        }
        var n = 0
        for (ch in s) {
            val d = digits[ch] ?: return null
            n = n * 10 + d
        }
        return n
    }

    // ------------------------------------------------------------------
    // 下一次触发时刻（纯函数）
    // ------------------------------------------------------------------

    /**
     * 严格晚于 [afterMillis] 的下一次触发（epoch 毫秒）；算不出返回 null（不崩）。
     *
     * @param repeat none 返回 null（一次性由 [nextTriggerAt] 用固定 `at` 处理）
     * @param hour/minute 本地钟面时间（0..23 / 0..59）
     * @param daysOfWeek weekly 用（ISO 1..7；空 = 无法计算 → null）
     * @param monthDay monthly 用（1..31；无该日的月份跳过）
     */
    fun nextAt(
        repeat: String,
        hour: Int,
        minute: Int,
        daysOfWeek: List<Int> = emptyList(),
        monthDay: Int = 0,
        afterMillis: Long,
        zone: ZoneId,
    ): Long? {
        val r = normalize(repeat)
        if (r == NONE) return null
        if (hour !in 0..23 || minute !in 0..59) return null
        return try {
            val after = Instant.ofEpochMilli(afterMillis)
            val base: LocalDate = after.atZone(zone).toLocalDate()
            fun at(date: LocalDate): ZonedDateTime = date.atTime(hour, minute).atZone(zone)
            fun strictlyAfter(c: ZonedDateTime): Boolean = c.toInstant().isAfter(after)
            when (r) {
                DAILY -> {
                    var c = at(base)
                    if (!strictlyAfter(c)) c = at(base.plusDays(1))
                    c.toInstant().toEpochMilli()
                }
                WEEKLY, WEEKDAYS, WEEKENDS -> {
                    val days = daysOf(r, daysOfWeek)
                    if (days.isEmpty()) return null
                    var found: ZonedDateTime? = null
                    for (add in 0..7) {
                        val d = base.plusDays(add.toLong())
                        if (d.dayOfWeek.value !in days) continue
                        val c = at(d)
                        if (strictlyAfter(c)) {
                            found = c
                            break
                        }
                    }
                    found?.toInstant()?.toEpochMilli()
                }
                MONTHLY -> {
                    if (monthDay !in 1..31) return null
                    val start = YearMonth.from(base)
                    var found: ZonedDateTime? = null
                    // 13 个月窗口：任意一个自然月序列里必有一个包含 29/30/31 日的月份
                    for (addM in 0..12) {
                        val ym = start.plusMonths(addM.toLong())
                        if (monthDay > ym.lengthOfMonth()) continue
                        val c = at(ym.atDay(monthDay))
                        if (strictlyAfter(c)) {
                            found = c
                            break
                        }
                    }
                    found?.toInstant()?.toEpochMilli()
                }
                else -> null
            }
        } catch (t: Throwable) {
            // 极值时间戳（toEpochMilli 溢出 / 超出 LocalDate 范围）→ null，绝不崩
            null
        }
    }

    /** 一条待触发提醒（一次性或重复）在 `afterMillis` 之后的下一次触发；过期的一次性返回 null。 */
    fun nextTriggerAt(entry: PendingOneShot, afterMillis: Long, zone: ZoneId): Long? {
        val r = normalize(entry.repeat)
        if (r == NONE) return if (entry.at > afterMillis) entry.at else null
        return nextAt(
            r,
            effectiveHour(entry, zone),
            effectiveMinute(entry, zone),
            entry.daysOfWeek,
            entry.monthDay,
            afterMillis,
            zone,
        )
    }

    /** 显式 hour 优先；老数据没有 hour 时从 `at` 的本地钟面时间推导（保持绝对时刻）。 */
    fun effectiveHour(entry: PendingOneShot, zone: ZoneId): Int {
        if (entry.hour in 0..23) return entry.hour
        return try {
            Instant.ofEpochMilli(entry.at).atZone(zone).hour
        } catch (t: Throwable) {
            0
        }
    }

    fun effectiveMinute(entry: PendingOneShot, zone: ZoneId): Int {
        if (entry.minute in 0..59) return entry.minute
        return try {
            Instant.ofEpochMilli(entry.at).atZone(zone).minute
        } catch (t: Throwable) {
            0
        }
    }

    /**
     * 改重复类型（提醒页编辑用）：保留同一 `seq`，算出新的下一次触发时刻。
     *
     * 规则：
     *  - 改成 `weekly`：原来就是 weekly 且选了星期 → 保留；否则默认取当前触发日的星期（"每周X"）；
     *  - 改成 `monthly`：原来就是 monthly 且有合法日期 → 保留；否则取当前触发日的几号；
     *  - 改成 `none`：保持当前下一次触发时刻作为一次性 `at`（已过期的一次性无法改，返回 null）；
     *  - 钟面时间 hour/minute 取当前下一次触发的本地时间。
     *
     * 返回 null = 算不出下一次（调用方不得改盘/取消旧闹钟）。
     */
    fun retarget(entry: PendingOneShot, newRepeat: String, nowMillis: Long, zone: ZoneId): PendingOneShot? {
        val r = normalize(newRepeat)
        val base: Long = if (entry.at > nowMillis) {
            entry.at
        } else {
            nextTriggerAt(entry, nowMillis, zone) ?: entry.at
        }
        val baseZ: ZonedDateTime = try {
            Instant.ofEpochMilli(base).atZone(zone)
        } catch (t: Throwable) {
            return null
        }
        val h = baseZ.hour
        val m = baseZ.minute
        if (r == NONE) {
            if (base <= nowMillis) return null
            return entry.copy(
                repeat = NONE, daysOfWeek = emptyList(), monthDay = 0,
                hour = -1, minute = -1, at = base,
            )
        }
        val days = when (r) {
            WEEKLY -> {
                val old = normalizeDays(entry.daysOfWeek)
                if (normalize(entry.repeat) == WEEKLY && old.isNotEmpty()) old
                else listOf(baseZ.dayOfWeek.value)
            }
            else -> emptyList()
        }
        val md = when (r) {
            MONTHLY -> if (normalize(entry.repeat) == MONTHLY && entry.monthDay in 1..31) entry.monthDay
            else baseZ.dayOfMonth
            else -> 0
        }
        val next = nextAt(r, h, m, days, md, nowMillis, zone) ?: return null
        return entry.copy(
            repeat = r, daysOfWeek = days, monthDay = md,
            hour = h, minute = m, at = next,
        )
    }
}
