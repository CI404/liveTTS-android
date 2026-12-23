package com.livetts.android.core.nlreminder

import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

/**
 * 自然语言提醒 / 闹钟 / 日程的**纯函数解析器**（对齐鸿蒙 2.0.1 `services/NLReminder.ets` 的纯函数区）。
 *
 * 一句话 → { action, at, repeat, title, confirmText, confirmJa, hour, minute, daysOfWeek, ... }。
 * 不碰 Android API、不读系统时钟（`nowMs` 与 `zone` 显式传入），JVM 单测可钉死时间。
 *
 * 口径摘要（详见 docs/ASSISTANT_PROACTIVE.md §2，鸿蒙为只读参考）：
 *  - 相对：30分钟后 / 半小时后 / 2小时后 / 3天后（≤7 天，`schedule='timer'`）；
 *  - 钟点：明早7点 / 12:30 / 下午3:30 / 晚上10点半 / 8点05分；时段词 凌晨..深夜；日语 朝/昼/夕方/夜/午前/午後；
 *  - 日期：今天/明天/后天/大后天、今早/明晚/今晚，星期一（周一为一周开始）；
 *  - 重复：每天/每周一三五/工作日/周末/每月N号，日语 毎日/毎週月曜日/毎月N日；
 *  - 闹钟 vs 提醒：含「闹钟/闹铃/叫我/叫醒/起床/アラーム/目覚まし/起こして」→ alarm；
 *  - 「时间 + 事项」命令也算提醒（`下周二下午3点开会`），但提问/天气/闲聊返回 none；
 *  - 取消：`取消吃药提醒` / `取消所有提醒` / `取消明天7点的闹钟`；
 *  - 无可靠时间（含已过的明确日期、>7 天相对、「一点」歧义）一律 none 并要求确认，绝不猜。
 */
const val ACT_REMINDER: String = "reminder"
const val ACT_ALARM: String = "alarm"
const val ACT_CANCEL: String = "cancel"
const val ACT_NONE: String = "none"

const val REPEAT_NONE: String = "none"
const val REPEAT_DAILY: String = "daily"
const val REPEAT_WEEKLY: String = "weekly"
const val REPEAT_WEEKDAYS: String = "weekdays"
const val REPEAT_WEEKENDS: String = "weekends"
const val REPEAT_MONTHLY: String = "monthly"

/** 相对时间最长支持 7 天（更远请说具体日期） */
const val NL_MAX_RELATIVE_SEC: Int = 7 * 86400

/**
 * 解析结果（[parseReminderText] 的返回值）。必需字段：action / at / repeat / title / confirmText。
 * 其余字段给执行器与测试用：confirmJa 不含阿拉伯数字，可直接送 TTS。
 */
data class ReminderParseResult(
    /** 'reminder' | 'alarm' | 'cancel' | 'none' */
    var action: String,
    /** 首次触发的本地时间戳（ms）；none 为 null，cancel 无可靠时间时为 null */
    var at: Long?,
    /** 'none' | 'daily' | 'weekly' | 'weekdays' | 'weekends' | 'monthly' */
    var repeat: String,
    /** 事件内容（如「吃药」「开会」；没说是空串） */
    var title: String,
    /** 中文确认/追问句（none 时是要求确认的追问） */
    var confirmText: String,
    /** 日语确认/追问句（不含阿拉伯数字，可直接送 TTS） */
    var confirmJa: String,
    var lang: String,
    /** 本地时刻（重复/日历用）；-1 = 无 */
    var hour: Int,
    var minute: Int,
    /** 重复提醒的星期列表：1=周一 … 7=周日；不重复为空数组 */
    var daysOfWeek: List<Int>,
    /** 每月几号（repeat='monthly' 时 1..31，否则 0） */
    var monthDay: Int,
    /** >0 表示「N 秒后」型；at 已算好 */
    var relativeSec: Int,
    /** 调度形态：'timer' | 'alarm' | 'calendar' | 'none' */
    var schedule: String,
    /** 解析/失败原因码：ok:… / none:… / cancel:… */
    var reason: String,
    /** 命中的时间短语（诊断/测试用） */
    var rawTime: String,
)

private data class NlRepeatMatch(
    val ok: Boolean,
    val repeat: String,
    val daysOfWeek: List<Int>,
    val monthDay: Int,
    val start: Int,
    val end: Int,
    val periodHint: String,
)

private data class NlDayMatch(
    val ok: Boolean,
    val offset: Int,
    val start: Int,
    val end: Int,
    val periodHint: String,
)

private data class NlWeekdayMatch(
    val ok: Boolean,
    val weekday: Int,
    val weekMode: String,
    val start: Int,
    val end: Int,
)

private data class NlClockHit(
    val ok: Boolean,
    val hour: Int,
    val minute: Int,
    val start: Int,
    val end: Int,
    val raw: String,
    /** 'cjk'（点/時）或 'colon'（HH:MM） */
    val style: String,
    /** cjk 型的小时原文（用于判断「一点」歧义） */
    val hourToken: String,
)

private data class NlTimeMatch(
    val ok: Boolean,
    /** 是否找到了钟点/相对时间（即使因为已过去/太远而不 ok，也可能为 true） */
    val hasClock: Boolean,
    val at: Long,
    val hour: Int,
    val minute: Int,
    val relativeSec: Int,
    val repeat: String,
    val daysOfWeek: List<Int>,
    val weekday: Int,
    val monthDay: Int,
    val start: Int,
    val end: Int,
    val phraseStart: Int,
    val phraseEnd: Int,
    val raw: String,
    val rawRepeat: String,
    val reason: String,
)

private fun nlPad2(n: Int): String = if (n < 10) "0$n" else "$n"

private fun nlHasKana(s: String): Boolean {
    for (i in s.indices) {
        val c = s[i].code
        if ((c in 0x3041..0x3096) || (c in 0x30A1..0x30FA)) return true
    }
    return false
}

/** 全角数字/冒号/空格归一化（只在解析内部用，不改用户原文落盘） */
private fun nlNormalize(raw: String?): String {
    val s = raw ?: ""
    val sb = StringBuilder(s.length)
    for (i in s.indices) {
        val ch = s[i]
        val code = ch.code
        when {
            code in 0xFF10..0xFF19 -> sb.append((code - 0xFF10 + 0x30).toChar())
            ch == '：' -> sb.append(':')
            ch == '　' -> sb.append(' ')
            else -> sb.append(ch)
        }
    }
    return sb.toString().replace(Regex("\\s+"), " ").trim()
}

/** 中文/日文数字（含阿拉伯）→ 数字；认不出返回 -1。支持 0-999（十/百） */
fun nlToNumber(s: String): Int {
    val t = s.trim()
    if (t.isEmpty()) return -1
    if (Regex("^[0-9]+$").matches(t)) return t.toLongOrNull()?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt() ?: -1
    var total = 0
    var pending = -1
    for (i in t.indices) {
        val ch = t[i]
        var d = -1
        when (ch) {
            '〇', '零' -> d = 0
            '一' -> d = 1
            '二', '两' -> d = 2
            '三' -> d = 3
            '四' -> d = 4
            '五' -> d = 5
            '六' -> d = 6
            '七' -> d = 7
            '八' -> d = 8
            '九' -> d = 9
        }
        if (ch == '十') {
            total += (if (pending < 0) 1 else pending) * 10
            pending = -1
            continue
        }
        if (ch == '百') {
            total += (if (pending < 0) 1 else pending) * 100
            pending = -1
            continue
        }
        if (d < 0) return -1
        pending = d
    }
    if (pending >= 0) total += pending
    return total
}

// ---------------- 星期/日期小工具 ----------------

/** 1=周一 … 7=周日（与 reminderAgentManager.daysOfWeek / java.time.DayOfWeek 约定一致）→ JS getDay() 的 0=周日 … 6=周六 */
private fun nlAgentToJs(agentDay: Int): Int = if (agentDay == 7) 0 else agentDay

private fun nlJsToAgent(jsDay: Int): Int = if (jsDay == 0) 7 else jsDay

private fun nlWeekdayZh(jsDay: Int): String {
    val names = listOf("周日", "周一", "周二", "周三", "周四", "周五", "周六")
    return names[((jsDay % 7) + 7) % 7]
}

private fun nlWeekdayKanji(jsDay: Int): String {
    val names = listOf("日", "月", "火", "水", "木", "金", "土")
    return names[((jsDay % 7) + 7) % 7]
}

private fun nlWeekdayKana(jsDay: Int): String {
    val names = listOf("にち", "げつ", "か", "すい", "もく", "きん", "ど")
    return names[((jsDay % 7) + 7) % 7]
}

private fun nlLocalDate(ms: Long, zone: ZoneId): LocalDate =
    Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()

/** 等价于 JS `new Date(y, month0, day, hour, minute, 0, 0)`：允许 day 溢出/负数（先取当月 1 日再加减）。 */
private fun nlLocalDateTime(
    year: Int,
    month0: Int,
    day: Int,
    hour: Int,
    minute: Int,
): java.time.LocalDateTime {
    val clampMonth = Math.floorDiv(month0, 12)
    val y = year + clampMonth
    val m = Math.floorMod(month0, 12)
    return LocalDate.of(y, m + 1, 1)
        .plusDays((day - 1).toLong())
        .atTime(hour, minute, 0, 0)
}

private fun nlAt(
    year: Int,
    month0: Int,
    day: Int,
    hour: Int,
    minute: Int,
    zone: ZoneId,
): Long = nlLocalDateTime(year, month0, day, hour, minute).atZone(zone).toInstant().toEpochMilli()

private fun nlDayDiff(targetMs: Long, nowMs: Long, zone: ZoneId): Int =
    java.time.temporal.ChronoUnit.DAYS.between(nlLocalDate(nowMs, zone), nlLocalDate(targetMs, zone)).toInt()

private fun nlWeekdayCharToJs(ch: Char): Int = when (ch) {
    '日', '天', '7', '0' -> 0
    '一', '1' -> 1
    '二', '2' -> 2
    '三', '3' -> 3
    '四', '4' -> 4
    '五', '5' -> 5
    '六', '6' -> 6
    else -> -1
}

private fun nlJaKanjiWeekdayToJs(ch: Char): Int = when (ch) {
    '日' -> 0
    '月' -> 1
    '火' -> 2
    '水' -> 3
    '木' -> 4
    '金' -> 5
    '土' -> 6
    else -> -1
}

// ---------------- 重复 / 星期 / 日期词 ----------------

private fun nlNoRepeat(): NlRepeatMatch =
    NlRepeatMatch(false, REPEAT_NONE, emptyList(), 0, -1, -1, "")

private fun nlMatchRepeat(t: String): NlRepeatMatch {
    // 中文「每周一 / 每周一三五」
    Regex("每(?:个)?(?:周|星期|礼拜)([一二三四五六日天1-7]{1,7})").find(t)?.let { m ->
        val days = ArrayList<Int>()
        val raw = m.groupValues[1]
        for (i in raw.indices) {
            val js = nlWeekdayCharToJs(raw[i])
            if (js >= 0) {
                val agent = nlJsToAgent(js)
                if (agent !in days) days.add(agent)
            }
        }
        if (days.isNotEmpty()) {
            days.sort()
            return NlRepeatMatch(true, REPEAT_WEEKLY, days, 0, m.range.first, m.range.last + 1, "")
        }
    }

    // 日文「毎週月曜日 / 毎週平日」
    if (Regex("毎週平日|毎平日").containsMatchIn(t)) {
        val m = Regex("毎週平日|毎平日").find(t)!!
        return NlRepeatMatch(
            true, REPEAT_WEEKDAYS, listOf(1, 2, 3, 4, 5), 0,
            m.range.first, m.range.last + 1, "",
        )
    }
    Regex("毎週\\s*(月|火|水|木|金|土|日)曜日?").find(t)?.let { m ->
        val js = nlJaKanjiWeekdayToJs(m.groupValues[1][0])
        if (js >= 0) {
            return NlRepeatMatch(
                true, REPEAT_WEEKLY, listOf(nlJsToAgent(js)), 0,
                m.range.first, m.range.last + 1, "",
            )
        }
    }
    Regex("毎週末").find(t)?.let { m ->
        return NlRepeatMatch(true, REPEAT_WEEKENDS, listOf(6, 7), 0, m.range.first, m.range.last + 1, "")
    }

    // 中文工作日 / 周末
    Regex("每(?:个)?工作日|工作日").find(t)?.let { m ->
        return NlRepeatMatch(
            true, REPEAT_WEEKDAYS, listOf(1, 2, 3, 4, 5), 0,
            m.range.first, m.range.last + 1, "",
        )
    }
    Regex("每(?:个)?周末").find(t)?.let { m ->
        return NlRepeatMatch(true, REPEAT_WEEKENDS, listOf(6, 7), 0, m.range.first, m.range.last + 1, "")
    }

    // 每月 N 号 / 毎月 N 日
    Regex("每(?:个)?月\\s*([0-9]{1,2}|[〇零一二两三四五六七八九十]{1,3})\\s*[号日]").find(t)?.let { m ->
        val day = nlToNumber(m.groupValues[1])
        if (day in 1..31) {
            return NlRepeatMatch(true, REPEAT_MONTHLY, emptyList(), day, m.range.first, m.range.last + 1, "")
        }
    }
    Regex("毎月\\s*([0-9]{1,2}|[一二三四五六七八九十]{1,3})\\s*日").find(t)?.let { m ->
        val day = nlToNumber(m.groupValues[1])
        if (day in 1..31) {
            return NlRepeatMatch(true, REPEAT_MONTHLY, emptyList(), day, m.range.first, m.range.last + 1, "")
        }
    }

    // 每天 / 每日 / 天天 / 每早 / 每晚 / 毎日 / 毎朝 / 毎晩 / 毎夕
    Regex("每(?:一)?天|每日|天天|每早|每晨|每晚").find(t)?.let { m ->
        var hint = ""
        if (m.value == "每早" || m.value == "每晨") hint = "早上" else if (m.value == "每晚") hint = "晚上"
        return NlRepeatMatch(
            true, REPEAT_DAILY, listOf(1, 2, 3, 4, 5, 6, 7), 0,
            m.range.first, m.range.last + 1, hint,
        )
    }
    Regex("毎日|毎朝|毎晩|毎夕").find(t)?.let { m ->
        var hint = ""
        if (m.value == "毎朝") hint = "早上" else if (m.value == "毎晩") hint = "晚上" else if (m.value == "毎夕") hint = "傍晚"
        return NlRepeatMatch(
            true, REPEAT_DAILY, listOf(1, 2, 3, 4, 5, 6, 7), 0,
            m.range.first, m.range.last + 1, hint,
        )
    }
    return nlNoRepeat()
}

private fun nlMatchWeekday(t: String): NlWeekdayMatch {
    val none = NlWeekdayMatch(false, -1, "", -1, -1)
    // 中文：下周二 / 这周五 / 本周日 / 周二
    Regex("(下|这|本|上)?(?:个)?(?:周|星期|礼拜)([一二三四五六日天1-7])").find(t)?.let { m ->
        val js = nlWeekdayCharToJs(m.groupValues[2][0])
        if (js >= 0) {
            val mode = when (m.groupValues[1]) {
                "下" -> "next"
                "这", "本" -> "this"
                "上" -> "last"
                else -> ""
            }
            return NlWeekdayMatch(true, js, mode, m.range.first, m.range.last + 1)
        }
    }
    // 日文：来週の火曜日 / 今週の金曜日 / 先週の月曜日 / 火曜日
    Regex("(来週|今週|先週)?\\s*(?:の)?\\s*(月|火|水|木|金|土|日)曜日?").find(t)?.let { m ->
        val js = nlJaKanjiWeekdayToJs(m.groupValues[2][0])
        if (js >= 0) {
            val mode = when (m.groupValues[1]) {
                "来週" -> "next"
                "今週" -> "this"
                "先週" -> "last"
                else -> ""
            }
            return NlWeekdayMatch(true, js, mode, m.range.first, m.range.last + 1)
        }
    }
    return none
}

private fun nlMatchDay(t: String): NlDayMatch {
    val none = NlDayMatch(false, -1, -1, -1, "")
    val tokens = listOf(
        "大后天", "大後天", "明後日", "后天", "後天", "あさって", "明早", "明晨", "明晚",
        "明天", "明日", "あした", "あす", "今天", "今日", "きょう", "今早", "今晨", "今晚", "今夜", "今朝",
    )
    val offsets = listOf(3, 3, 2, 2, 2, 2, 1, 1, 1, 1, 1, 1, 1, 0, 0, 0, 0, 0, 0, 0, 0)
    val hints = listOf(
        "", "", "", "", "", "", "早上", "早上", "晚上",
        "", "", "", "", "", "", "", "早上", "早上", "晚上", "晚上", "早上",
    )
    var best = NlDayMatch(false, -1, -1, -1, "")
    for (i in tokens.indices) {
        val idx = t.indexOf(tokens[i])
        if (idx < 0) continue
        val end = idx + tokens[i].length
        if (!best.ok || idx < best.start || (idx == best.start && end > best.end)) {
            best = NlDayMatch(true, offsets[i], idx, end, hints[i])
        }
    }
    return if (best.ok) best else none
}

// ---------------- 钟点 ----------------

private fun nlMatchClock(t: String): NlClockHit {
    val none = NlClockHit(false, -1, -1, -1, -1, "", "", "")
    val colonRe = Regex("([0-9]{1,2})\\s*:\\s*([0-9]{2})")
    val cjkRe = Regex("([0-9]{1,2}|[〇零一二两三四五六七八九十]{1,3})\\s*[点时點時]\\s*(半|一刻|三刻|整|钟)?")
    val cm = colonRe.find(t)
    val jm = cjkRe.find(t)
    var useColon = false
    if (cm != null && jm != null) {
        useColon = cm.range.first <= jm.range.first
    } else if (cm != null) {
        useColon = true
    } else if (jm == null) {
        return none
    }
    if (useColon && cm != null) {
        val hour = cm.groupValues[1].toIntOrNull() ?: return none
        val minute = cm.groupValues[2].toIntOrNull() ?: return none
        if (hour < 0 || hour > 24 || minute < 0 || minute > 59) return none
        return NlClockHit(
            true, if (hour == 24) 0 else hour, minute,
            cm.range.first, cm.range.last + 1, cm.value, "colon", cm.groupValues[1],
        )
    }
    if (jm == null) return none
    var hour = nlToNumber(jm.groupValues[1])
    if (hour < 0 || hour > 24) return none
    if (hour == 24) hour = 0
    var minute = 0
    var end = jm.range.last + 1
    val mod = jm.groupValues.getOrNull(2) ?: ""
    if (mod == "半") {
        minute = 30
    } else if (mod == "一刻") {
        minute = 15
    } else if (mod == "三刻") {
        minute = 45
    } else if (mod == "整" || mod == "钟") {
        minute = 0
    } else {
        val rest = t.substring(end)
        Regex("^([0-9]{1,2}|[〇零一二三四五六七八九十]{1,3})\\s*分").find(rest)?.let { mm ->
            minute = nlToNumber(mm.groupValues[1])
            end += mm.value.length
        }
    }
    if (minute < 0 || minute > 59) return none
    return NlClockHit(
        true, hour, minute, jm.range.first, end,
        t.substring(jm.range.first, end), "cjk", jm.groupValues[1],
    )
}

/** 找钟点前最近的时段词（「下午」「朝」「午後」…）；找不到返回空串 */
private fun nlFindPeriod(t: String, clockStart: Int): String {
    val tokens = listOf(
        "凌晨", "清晨", "早上", "早晨", "上午", "中午", "午后", "下午", "傍晚",
        "晚上", "夜里", "夜晚", "晚间", "深夜", "半夜", "今早", "今晨", "今晚", "今夜", "明早", "明晨",
        "明晚", "明朝", "毎朝", "毎晩", "毎夕", "每早", "每晚", "朝", "昼", "夕方", "夜", "晩", "午前", "午後",
    )
    var best = ""
    var bestEnd = -1
    for (tok in tokens) {
        val idx = t.lastIndexOf(tok, clockStart - 1)
        if (idx < 0) continue
        val end = idx + tok.length
        if (end > clockStart) continue
        if (clockStart - end > 12) continue
        if (end > bestEnd || (end == bestEnd && tok.length > best.length)) {
            best = tok
            bestEnd = end
        }
    }
    return best
}

private fun nlPeriodKind(period: String): String {
    if (period.isEmpty()) return ""
    if (Regex("凌晨|清晨|早上|早晨|上午|今早|今晨|明早|明晨|毎朝|每早|朝|明朝").containsMatchIn(period)) return "morning"
    if (Regex("中午|昼").containsMatchIn(period)) return "noon"
    if (Regex("午后|下午|午後|傍晚|夕方").containsMatchIn(period)) return "afternoon"
    if (Regex("深夜|半夜").containsMatchIn(period)) return "deep"
    if (Regex("晚上|夜里|夜晚|晚间|今晚|今夜|明晚|毎晩|每晚|夜|晩").containsMatchIn(period)) return "evening"
    return ""
}

// ---------------- 时间解析主函数 ----------------

private fun nlNoneTimeMatch(reason: String, hasClock: Boolean, raw: String): NlTimeMatch =
    NlTimeMatch(
        false, hasClock, 0, -1, -1, 0, REPEAT_NONE, emptyList(), -1, 0,
        -1, -1, -1, -1, raw, "", reason,
    )

/**
 * 从一句话里解析时间（相对 / 钟点 / 星期 / 重复）。`nowMs` 显式传入，便于单测。
 */
private fun nlMatchTimeInternal(t: String, nowMs: Long, zone: ZoneId): NlTimeMatch {
    val now = Instant.ofEpochMilli(nowMs).atZone(zone)
    val baseY = now.year
    val baseM = now.monthValue - 1
    val baseD = now.dayOfMonth
    val todayJs = now.dayOfWeek.value % 7 // 0=周日 … 6=周六（与 JS getDay 一致）

    // ---- 1) 相对时间：「30分钟后」「半小时后」「2時間後」 ----
    val relRe = Regex(
        "(半|[0-9]+|[〇零一二两三四五六七八九十百]+)\\s*(?:个)?\\s*" +
            "(秒钟|秒|分钟|分|个小时|小时|钟头|時間|时间|日|天)\\s*" +
            "(?:之后|以后|过后|以後|之後|後|后|ご|以内|内)",
    )
    relRe.find(t)?.let { rm ->
        val unit = rm.groupValues[2]
        val unitSec = when (unit) {
            "秒钟", "秒" -> 1
            "个小时", "小时", "钟头", "時間", "时间" -> 3600
            "日", "天" -> 86400
            else -> 60
        }
        var sec = 0L
        if (rm.groupValues[1] == "半") {
            sec = unitSec / 2L
        } else {
            val n = nlToNumber(rm.groupValues[1])
            if (n > 0) sec = n.toLong() * unitSec
        }
        val spanStart = rm.range.first
        val spanEnd = rm.range.last + 1
        if (sec <= 0) {
            return nlNoneTimeMatch("none:invalid-time", true, rm.value)
        }
        if (sec > NL_MAX_RELATIVE_SEC) {
            return nlNoneTimeMatch("none:too-far", true, rm.value).copy(
                start = spanStart, end = spanEnd, phraseStart = spanStart, phraseEnd = spanEnd,
            )
        }
        val atMs = nowMs + sec * 1000L
        val atDate = Instant.ofEpochMilli(atMs).atZone(zone)
        return NlTimeMatch(
            ok = true, hasClock = true, at = atMs, hour = atDate.hour, minute = atDate.minute,
            relativeSec = sec.toInt(), repeat = REPEAT_NONE, daysOfWeek = emptyList(),
            weekday = -1, monthDay = 0, start = spanStart, end = spanEnd,
            phraseStart = spanStart, phraseEnd = spanEnd,
            raw = rm.value, rawRepeat = "", reason = "ok:relative",
        )
    }

    // ---- 2) 重复 / 星期 / 日 / 钟点 ----
    val rep = nlMatchRepeat(t)
    val wd = if (rep.repeat == REPEAT_WEEKLY) NlWeekdayMatch(false, -1, "", -1, -1) else nlMatchWeekday(t)
    val day = nlMatchDay(t)
    val clock = nlMatchClock(t)
    if (!clock.ok) {
        return nlNoneTimeMatch("none:no-time", false, "")
    }
    val period = nlFindPeriod(t, clock.start)
    var hour = clock.hour
    val minute = clock.minute

    // 「快一点 / 早一点」里的「一点」不是 1 点：中文小时字面为「一」时，要求前面有日期/时段/重复词
    if (clock.style == "cjk" && clock.hourToken == "一" && period.isEmpty() && !day.ok && !wd.ok && !rep.ok) {
        return nlNoneTimeMatch("none:ambiguous-clock", false, clock.raw)
    }

    val kind = nlPeriodKind(period)
    var rollMidnight = false
    when (kind) {
        "morning" -> if (hour == 12) hour = 0
        "noon" -> if (hour in 1..3) hour += 12
        "afternoon" -> if (hour == 12) {
            hour = 12
        } else if (hour < 12) {
            hour += 12
        }
        "evening" -> if (hour == 12) {
            hour = 0
            rollMidnight = true
        } else if (hour >= 6 && hour < 12) {
            hour += 12
        }
        "deep" -> if (hour == 12) hour = 0
    }
    if (hour < 0 || hour > 23) {
        return nlNoneTimeMatch("none:invalid-time", true, clock.raw)
    }

    // 短语起点：重复词 / 星期词 / 日期词 / 时段词 / 钟点，取最早出现的那个
    var phraseStart = clock.start
    if (period.isNotEmpty()) {
        val pIdx = t.lastIndexOf(period, clock.start - 1)
        if (pIdx >= 0 && pIdx < phraseStart) phraseStart = pIdx
    }
    if (day.ok && day.start >= 0 && day.start < phraseStart) phraseStart = day.start
    if (wd.ok && wd.start >= 0 && wd.start < phraseStart) phraseStart = wd.start
    var rawRepeat = ""
    if (rep.ok) {
        rawRepeat = t.substring(rep.start, rep.end)
        if (rep.start >= 0 && rep.start < phraseStart) phraseStart = rep.start
    }
    val phraseEnd = clock.end
    val rawTime = t.substring(phraseStart, phraseEnd)

    // ---- 3) 计算首次触发时间 ----
    var at = 0L
    var reason = "ok:clock"
    var daysOfWeek: List<Int> = emptyList()
    var explicitWeekday = -1
    var scheduleRepeat = rep.repeat

    if (rep.ok && rep.repeat == REPEAT_WEEKLY) {
        daysOfWeek = rep.daysOfWeek.toList()
        for (add in 0 until 21) {
            val c = nlAt(baseY, baseM, baseD + add, hour, minute, zone)
            if (c <= nowMs) continue
            val jsd = Instant.ofEpochMilli(c).atZone(zone).dayOfWeek.value % 7
            if (daysOfWeek.contains(nlJsToAgent(jsd))) {
                at = c
                break
            }
        }
        reason = "ok:weekly"
    } else if (rep.ok && (rep.repeat == REPEAT_DAILY || rep.repeat == REPEAT_WEEKDAYS || rep.repeat == REPEAT_WEEKENDS)) {
        daysOfWeek = rep.daysOfWeek.toList()
        for (add in 0 until 8) {
            val c = nlAt(baseY, baseM, baseD + add, hour, minute, zone)
            if (c <= nowMs) continue
            val jsd = Instant.ofEpochMilli(c).atZone(zone).dayOfWeek.value % 7
            if (daysOfWeek.contains(nlJsToAgent(jsd))) {
                at = c
                break
            }
        }
        reason = when (rep.repeat) {
            REPEAT_DAILY -> "ok:daily"
            REPEAT_WEEKDAYS -> "ok:weekdays"
            else -> "ok:weekends"
        }
    } else if (rep.ok && rep.repeat == REPEAT_MONTHLY) {
        val mday = rep.monthDay
        for (addM in 0 until 13) {
            val y = baseY + Math.floorDiv(baseM + addM, 12)
            val mo = Math.floorMod(baseM + addM, 12)
            val probeDate = LocalDate.of(y, mo + 1, 1).plusDays((mday - 1).toLong())
            if (probeDate.monthValue - 1 != mo || probeDate.dayOfMonth != mday) continue
            val probeMs = probeDate.atTime(hour, minute, 0, 0).atZone(zone).toInstant().toEpochMilli()
            if (probeMs > nowMs) {
                at = probeMs
                break
            }
        }
        reason = "ok:monthly"
    } else if (wd.ok) {
        explicitWeekday = wd.weekday
        daysOfWeek = listOf(nlJsToAgent(wd.weekday))
        val todayIdx = (todayJs + 6) % 7
        val targetIdx = (wd.weekday + 6) % 7
        var delta = (targetIdx - todayIdx + 7) % 7
        if (wd.weekMode == "next") {
            delta = 7 - todayIdx + targetIdx
        }
        var c = nlAt(baseY, baseM, baseD + delta, hour, minute, zone)
        when (wd.weekMode) {
            "last" -> {
                at = 0
                reason = "none:past"
            }
            "this" -> {
                if (c <= nowMs) {
                    reason = "none:past"
                } else {
                    at = c
                    reason = "ok:weekday-this"
                }
            }
            else -> {
                if (c <= nowMs) c += 7 * 86400000L
                at = c
                reason = "ok:weekday"
            }
        }
        scheduleRepeat = REPEAT_NONE
    } else {
        // 一次性（或重复的「日期」部分不参与）
        var offset = 0
        var explicit = false
        if (day.ok) {
            offset = day.offset
            explicit = true
        }
        if (rollMidnight && !rep.ok) {
            offset += 1
            explicit = true
        }
        var c = nlAt(baseY, baseM, baseD + offset, hour, minute, zone)
        if (explicit) {
            if (c <= nowMs) {
                at = 0
                reason = "none:past"
            } else {
                at = c
                reason = "ok:clock"
            }
        } else {
            if (c <= nowMs) c = nlAt(baseY, baseM, baseD + 1, hour, minute, zone)
            at = c
            reason = "ok:clock"
        }
    }

    return NlTimeMatch(
        ok = at > 0, hasClock = true, at = at, hour = hour, minute = minute, relativeSec = 0,
        repeat = scheduleRepeat, daysOfWeek = daysOfWeek, weekday = explicitWeekday, monthDay = rep.monthDay,
        start = clock.start, end = clock.end, phraseStart = phraseStart, phraseEnd = phraseEnd,
        raw = rawTime, rawRepeat = rawRepeat, reason = reason,
    )
}

// ---------------- 文本清理 / 标题提取 ----------------

private fun nlTrimEdges(s: String): String {
    var out = s.replace(Regex("\\s+"), " ").trim()
    var guard = 0
    while (guard < 12 && out.isNotEmpty()) {
        guard++
        val before = out
        out = out.replace(Regex("^[，,。、.！!？?～~：:;；\\s]+"), "")
        out = out.replace(Regex("[，,。、.！!？?～~：:;；\\s]+$"), "")
        out = out.replace(Regex("^(?:に|は|が|を|で|の|は|も|と|的|请|幫我|帮我|麻烦)\\s*"), "")
        out = out.replace(
            Regex("\\s*(?:吧|哦|啊|呀|的|好吗|可以吗|谢谢|一下|ね|よ|の|ください|下さい|お願いします|お願い|おねがい)$"),
            "",
        )
        if (out == before) break
    }
    if (out.length > 60) out = out.substring(0, 60).trim()
    return out
}

/** 去掉触发词/客套词后剩下的标题 */
private fun nlExtractTitle(rest: String): String {
    var out = " $rest "
    val removeAny = listOf(
        "提醒我一下", "提醒一下我", "提醒一下", "提醒下我", "提醒我", "提醒", "记得要", "记得", "别忘了", "别忘记",
        "不要忘了", "不要忘记", "叫我起床", "叫我起来", "叫醒我", "喊我起床", "叫我", "叫醒", "闹钟", "闹铃",
        "リマインドして", "リマインド", "思い出させて", "知らせて", "しらせて", "教えて", "おしえて", "忘れないで",
        "起こして", "おこして", "目覚まし", "アラーム", "起床", "セットして", "設定して", "かけて", "をかけて",
    )
    for (tok in removeAny) out = out.replace(tok, " ")
    out = nlTrimEdges(out)
    // 日文句尾的「よう」（「〜するようリマインドして」→「〜する」）
    out = out.replace(Regex("\\s*よう$"), "").trim()
    out = nlTrimEdges(out)
    return out
}

/** 去掉时间短语后的剩余文本是不是一个「可以当提醒事项」的陈述（而不是提问/闲聊） */
private fun nlIsCommandTitle(title: String): Boolean {
    if (title.isEmpty()) return false
    if (Regex("[?？]").containsMatchIn(title)) return false
    if (Regex("(吗|呢|几点|什么时候|什么|怎么|为什么|哪天|几号|星期几|周几|会不会|是不是|有没有|能不能|可不可以|要不要)\\s*$").containsMatchIn(title)) return false
    if (Regex("几点|什么时候|为什么|会不会|是不是|有没有|能不能|可不可以|怎么|什么|哪天|几号|星期几|周几").containsMatchIn(title)) return false
    if (Regex("天气|气温|温度|下雨|下雪|下冰雹|天気|気温|雨|雪|降水").containsMatchIn(title)) return false
    if (Regex("^(你|我|他|她|它|咱|我们|你们|他们|可能|大概|也许|应该|估计|或许|有空|没事|在吗|今度|あとで)").containsMatchIn(title)) return false
    if (Regex("(ですか|ますか|でしょうか|ませんか|かな|の？)\\s*$").containsMatchIn(title)) return false
    if (title.length > 40) return false
    return true
}

private fun nlAlarmKeyword(t: String): Boolean =
    Regex("闹钟|闹铃|叫我起床|叫我起来|叫醒我|叫醒|喊我起床|叫我|起床|アラーム|目覚まし|めざまし|起こして|おこして").containsMatchIn(t)

private fun nlStrongRemindKeyword(t: String): Boolean =
    Regex("提醒|リマインド|知らせて|しらせて|教えて|おしえて|思い出させて|忘れないで").containsMatchIn(t)

private fun nlWeakRemindKeyword(t: String): Boolean =
    Regex("记得要|记得|别忘了|别忘记|不要忘了|不要忘记").containsMatchIn(t)

private fun nlCancelIntent(t: String): Boolean {
    val verb = Regex("取消|撤销|撤掉|删掉|删除|不要了|不用提醒|别再提醒|停止提醒|关闭提醒").containsMatchIn(t) ||
        Regex("キャンセル|取り消|とりけし|消して|けして|止めて|やめて|とめて").containsMatchIn(t)
    val obj = Regex("提醒|闹钟|闹铃|日程|通知|预约|アラーム|リマインド|目覚まし|予定|通知|リマインダー").containsMatchIn(t)
    return verb && obj
}

/** 这句话是否该由 NL 提醒接管（提醒/闹钟/取消关键词，或「时间 + 事项」命令） */
fun nlLooksLikeReminderCommand(
    text: String,
    nowMs: Long = System.currentTimeMillis(),
    zone: ZoneId = ZoneId.systemDefault(),
): Boolean {
    val t = nlNormalize(text)
    if (t.isEmpty()) return false
    if (nlCancelIntent(t)) return true
    if (nlAlarmKeyword(t) || nlStrongRemindKeyword(t)) return true
    val p = nlParseInternal(t, nowMs, zone)
    if (p.action == ACT_REMINDER || p.action == ACT_ALARM) return true
    if (nlWeakRemindKeyword(t) && p.action == ACT_NONE && p.reason == "none:no-time") return true
    return false
}

// ---------------- 确认文案（中文 + 日语假名，日语不含阿拉伯数字） ----------------

private fun nlJaNum(n: Int): String {
    val d = listOf("ゼロ", "いち", "に", "さん", "よん", "ご", "ろく", "なな", "はち", "きゅう")
    if (n <= 0) return "ゼロ"
    if (n < 10) return d[n]
    if (n < 100) {
        val t = n / 10
        val o = n % 10
        val tens = if (t == 1) "じゅう" else d[t] + "じゅう"
        return if (o == 0) tens else tens + d[o]
    }
    return "ひゃく"
}

private fun nlJaHourWord(n: Int): String = when (n) {
    0 -> "れいじ"
    4 -> "よじ"
    7 -> "しちじ"
    9 -> "くじ"
    else -> nlJaNum(n) + "じ"
}

private fun nlJaMinuteWord(n: Int): String {
    val ones = listOf(
        "", "いっぷん", "にふん", "さんぷん", "よんぷん", "ごふん",
        "ろっぷん", "ななふん", "はっぷん", "きゅうふん", "じゅっぷん",
    )
    if (n <= 0) return ""
    if (n <= 10) return ones[n]
    val t = n / 10
    val o = n % 10
    val tens = if (t == 1) "じゅう" else nlJaNum(t) + "じゅう"
    return if (o == 0) tens + "ぷん" else tens + ones[o]
}

private fun nlJaClockWord(hour: Int, minute: Int): String {
    if (minute == 30) return nlJaHourWord(hour) + "はん"
    return nlJaHourWord(hour) + nlJaMinuteWord(minute)
}

private fun nlJaLaterWord(sec: Int): String {
    if (sec < 60) return nlJaNum(sec) + "びょう"
    val minutes = Math.round(sec / 60.0).toInt()
    if (minutes < 60) return nlJaMinuteWord(minutes) + "ご"
    if (minutes % 60 == 0 && minutes < 60 * 24) return nlJaNum(minutes / 60) + "じかんご"
    val h = minutes / 60
    val r = minutes % 60
    if (r == 0) return nlJaNum(h) + "じかんご"
    return nlJaNum(h) + "じかん" + nlJaMinuteWord(r) + "ご"
}

private fun nlDayLabelZh(at: Long, nowMs: Long, zone: ZoneId): String {
    val diff = nlDayDiff(at, nowMs, zone)
    if (diff == 0) return "今天"
    if (diff == 1) return "明天"
    if (diff == 2) return "后天"
    val d = Instant.ofEpochMilli(at).atZone(zone)
    return "${d.monthValue}月${d.dayOfMonth}日 ${nlWeekdayZh(d.dayOfWeek.value % 7)}"
}

private fun nlJaDayLabel(at: Long, nowMs: Long, zone: ZoneId): String {
    val diff = nlDayDiff(at, nowMs, zone)
    if (diff == 0) return "きょう"
    if (diff == 1) return "あした"
    if (diff == 2) return "あさって"
    val d = Instant.ofEpochMilli(at).atZone(zone)
    return nlJaNum(d.monthValue) + "がつ" + nlJaNum(d.dayOfMonth) + "にち"
}

private fun nlRepeatJaPrefix(p: ReminderParseResult): String {
    if (p.repeat == REPEAT_DAILY) return "まいにち "
    if (p.repeat == REPEAT_WEEKDAYS) return "へいじつ "
    if (p.repeat == REPEAT_WEEKENDS) return "しゅうまつ "
    if (p.repeat == REPEAT_WEEKLY) {
        val names = p.daysOfWeek.map { nlWeekdayKana(nlAgentToJs(it)) }
        return "まいしゅう " + names.joinToString("と") + "ようび "
    }
    if (p.repeat == REPEAT_MONTHLY) return "まいつき " + nlJaNum(p.monthDay) + "にち "
    return ""
}

private fun nlBuildConfirm(p: ReminderParseResult, nowMs: Long, zone: ZoneId) {
    val isAlarm = p.action == ACT_ALARM
    val verbJa = if (isAlarm) "おこすね" else "おしらせするね"
    val titlePart = if (p.title.isNotEmpty()) "「${p.title}」" else ""
    val titleJaPart = if (p.title.isNotEmpty()) "「${p.title}」" else ""
    var whenZh = ""
    var whenJa = ""

    if (p.schedule == "timer") {
        val sec = p.relativeSec
        val later = when {
            sec < 60 -> "$sec 秒"
            sec < 3600 -> "${Math.round(sec / 60.0)} 分钟"
            sec < 86400 -> {
                val mins = Math.round(sec / 60.0).toInt()
                val h = mins / 60
                val m = mins % 60
                if (m == 0) "$h 小时" else "$h 小时 $m 分钟"
            }
            else -> "${Math.round(sec / 86400.0)} 天"
        }
        whenZh = later + "后（" + nlPad2(p.hour) + ":" + nlPad2(p.minute) + "）"
        whenJa = nlJaLaterWord(sec) + "に"
    } else {
        val clockZh = nlPad2(p.hour) + ":" + nlPad2(p.minute)
        val clockJa = nlJaClockWord(p.hour, p.minute)
        if (p.repeat == REPEAT_NONE) {
            val at = p.at ?: nowMs
            whenZh = nlDayLabelZh(at, nowMs, zone) + " " + clockZh
            whenJa = nlJaDayLabel(at, nowMs, zone) + "の" + clockJa + "に"
        } else {
            val prefixZh = when (p.repeat) {
                REPEAT_DAILY -> "每天 "
                REPEAT_WEEKDAYS -> "每个工作日 "
                REPEAT_WEEKENDS -> "每个周末 "
                REPEAT_WEEKLY -> "每" + p.daysOfWeek.map { nlWeekdayZh(nlAgentToJs(it)) }.joinToString("、") + " "
                REPEAT_MONTHLY -> "每月 ${p.monthDay} 号 "
                else -> ""
            }
            whenZh = prefixZh + clockZh
            whenJa = nlRepeatJaPrefix(p) + clockJa + "に"
        }
    }

    if (isAlarm) {
        if (p.title.isNotEmpty()) {
            p.confirmText = "好，${whenZh}叫你，别忘了${titlePart}。"
            p.confirmJa = "${whenJa}、${verbJa}。${titleJaPart}もわすれないでね。"
        } else {
            p.confirmText = "好，${whenZh}叫你起床。"
            p.confirmJa = "${whenJa}、${verbJa}。"
        }
    } else {
        p.confirmText = "好，${whenZh}提醒你${titlePart}。"
        p.confirmJa = "${whenJa}、${verbJa}。" + (if (p.title.isNotEmpty()) "ないようは${titleJaPart}だよ。" else "")
    }
}

private fun nlBuildNone(
    p: ReminderParseResult,
    reason: String,
    rawTime: String,
    zone: ZoneId,
): ReminderParseResult {
    p.action = ACT_NONE
    p.at = null
    p.repeat = REPEAT_NONE
    p.relativeSec = 0
    p.schedule = "none"
    p.reason = reason
    p.rawTime = rawTime
    p.daysOfWeek = emptyList()
    p.monthDay = 0
    p.hour = -1
    p.minute = -1
    val titlePart = if (p.title.isNotEmpty()) "「${p.title}」" else ""
    p.confirmText = when (reason) {
        "none:no-time" -> {
            if (p.title.isNotEmpty()) {
                "什么时候提醒你${titlePart}？请说一个明确的时间，比如「明早7点」或「30分钟后」。"
            } else {
                "你想什么时候被提醒？请说一个明确的时间，比如「明早7点叫我」或「30分钟后提醒我」。"
            }
        }
        "none:past" -> {
            "那个时间已经过了" + (if (p.title.isNotEmpty()) "，要改成别的时间提醒你${titlePart}吗？" else "，请说一个还没到的时间。") +
                "比如「明早7点叫我」或「30分钟后提醒我」。"
        }
        "none:too-far" -> "超过 7 天的提醒我还记不住，请说一个近一点的时间，比如「下周二下午3点」。"
        "none:not-command" -> "这句话看起来不是在设置提醒。要设置提醒，可以这样说：「明早7点叫我」或「30分钟后提醒我」。"
        "none:no-content" -> "要提醒你什么事？可以这样说：「提醒我吃药」或「下周二下午3点开会」。"
        else -> "这个时间我没听清。请说一个明确的时间，比如「明早7点叫我」「每天8点提醒我吃药」。"
    }
    p.confirmJa = "いつおしらせすればいい？じかんをいってね。"
    if (nlHasKana(p.title)) p.lang = "ja"
    return p
}

// ---------------- 取消 ----------------

private fun nlParseCancel(
    t: String,
    lang: String,
    nowMs: Long,
    zone: ZoneId,
): ReminderParseResult {
    val tm = nlMatchTimeInternal(t, nowMs, zone)
    var work = t
    if (tm.hasClock && tm.phraseStart >= 0 && tm.phraseEnd > tm.phraseStart) {
        work = work.substring(0, tm.phraseStart) + " " + work.substring(tm.phraseEnd)
    }
    // 没有钟点时，日期/星期词也一起从标题里去掉
    work = work.replace(Regex("(下|这|本|上)?(?:个)?(?:周|星期|礼拜)[一二三四五六日天1-7]"), " ")
    work = work.replace(Regex("(来週|今週|先週|週末)?\\s*(?:の)?\\s*(月|火|水|木|金|土|日)曜日?"), " ")
    val dayTokens = listOf(
        "大后天", "大後天", "明後日", "后天", "後天", "あさって", "明早", "明晨", "明晚",
        "明天", "明日", "あした", "あす", "今天", "今日", "きょう", "今早", "今晨", "今晚", "今夜", "今朝",
    )
    for (tok in dayTokens) work = work.replace(tok, " ")
    val tokens = listOf(
        "取消", "撤销", "撤掉", "删掉", "删除", "不要了", "不用提醒", "别再提醒", "停止提醒", "关闭提醒",
        "キャンセルして", "キャンセル", "取り消して", "取り消し", "とりけし", "消して", "けして", "止めて", "やめて", "とめて",
        "提醒", "闹钟", "闹铃", "日程", "通知", "预约", "アラーム", "リマインド", "目覚まし", "予定", "リマインダー",
        "我的", "所有的", "所有", "全部", "一下", "吧", "哦", "请", "帮我", "麻烦", "を", "の", "て", "ください", "下さい", "お願い", "おねがい", "啊", "呀",
    )
    for (tok in tokens) work = work.replace(tok, " ")
    var title = nlTrimEdges(work)
    if (title.length > 60) title = title.substring(0, 60).trim()
    val p = ReminderParseResult(
        action = ACT_CANCEL,
        at = if (tm.ok) tm.at else null,
        repeat = if (tm.ok) tm.repeat else REPEAT_NONE,
        title = title,
        confirmText = "",
        confirmJa = "どのリマインドをけすの？",
        lang = lang,
        hour = tm.hour,
        minute = tm.minute,
        daysOfWeek = emptyList(),
        monthDay = 0,
        relativeSec = 0,
        schedule = "none",
        reason = "cancel:ok",
        rawTime = tm.raw,
    )
    if (tm.ok && tm.repeat != REPEAT_NONE) {
        p.daysOfWeek = tm.daysOfWeek.toList()
        p.monthDay = tm.monthDay
    }
    var where = ""
    if (tm.ok && tm.relativeSec > 0) {
        where = "那个 " + (if (tm.relativeSec < 3600) "${Math.round(tm.relativeSec / 60.0)} 分钟后" else "${Math.round(tm.relativeSec / 3600.0)} 小时后") + "的"
    } else if (tm.hasClock && tm.hour >= 0) {
        var prefix = ""
        if (tm.ok && tm.at > 0) {
            prefix = nlDayLabelZh(tm.at, nowMs, zone) + " "
        } else if (tm.repeat == REPEAT_DAILY) {
            prefix = "每天 "
        } else if (tm.repeat == REPEAT_WEEKLY) {
            prefix = "每周 "
        }
        where = prefix + nlPad2(tm.hour) + ":" + nlPad2(tm.minute) + " 的"
    }
    p.confirmText = when {
        title.isNotEmpty() -> "要取消「${title}」" + (if (where.isNotEmpty()) "（${where}）" else "") + "的提醒吗？"
        where.isNotEmpty() -> "要取消 ${where}提醒吗？"
        else -> "要取消所有用对话设置的提醒和闹钟吗？"
    }
    return p
}

// ---------------- 主解析 ----------------

private fun nlParseInternal(t: String, nowMs: Long, zone: ZoneId): ReminderParseResult {
    val lang = if (nlHasKana(t)) "ja" else "zh"
    val base = ReminderParseResult(
        action = ACT_NONE, at = null, repeat = REPEAT_NONE, title = "", confirmText = "", confirmJa = "", lang = lang,
        hour = -1, minute = -1, daysOfWeek = emptyList(), monthDay = 0, relativeSec = 0, schedule = "none",
        reason = "none:no-time", rawTime = "",
    )
    if (t.isEmpty()) {
        return nlBuildNone(base, "none:no-time", "", zone)
    }

    if (nlCancelIntent(t)) {
        return nlParseCancel(t, lang, nowMs, zone)
    }

    val tm = nlMatchTimeInternal(t, nowMs, zone)
    val hasAlarmKw = nlAlarmKeyword(t)
    val hasStrongRemindKw = nlStrongRemindKeyword(t)
    val hasWeakRemindKw = nlWeakRemindKeyword(t)

    // 时间短语删掉后剩下的文本 → 标题
    var rest = t
    if (tm.hasClock && tm.phraseStart >= 0 && tm.phraseEnd > tm.phraseStart) {
        rest = t.substring(0, tm.phraseStart) + " " + t.substring(tm.phraseEnd)
    }
    val title = nlExtractTitle(rest)
    base.title = title

    // 没有任何「提醒/闹钟」词，也没有可当事项的标题 → 不是提醒命令
    if (!hasAlarmKw && !hasStrongRemindKw && !hasWeakRemindKw) {
        if (!tm.hasClock) {
            base.title = ""
            return nlBuildNone(base, "none:no-time", "", zone)
        }
        if (Regex("[?？]\\s*$").containsMatchIn(t)) {
            return nlBuildNone(base, "none:not-command", tm.raw, zone)
        }
        if (title.isEmpty()) {
            return nlBuildNone(base, if (tm.ok) "none:no-content" else tm.reason, tm.raw, zone)
        }
        if (!nlIsCommandTitle(title)) {
            return nlBuildNone(base, "none:not-command", tm.raw, zone)
        }
    }

    // 有提醒/闹钟词，但时间没解析出来或不可靠 → none 并要求确认
    if (!tm.ok) {
        val why = if (tm.hasClock) tm.reason else "none:no-time"
        return nlBuildNone(base, why, tm.raw, zone)
    }

    val action = if (hasAlarmKw) ACT_ALARM else ACT_REMINDER
    val schedule = when {
        tm.relativeSec > 0 -> "timer"
        tm.repeat == REPEAT_DAILY || tm.repeat == REPEAT_WEEKLY || tm.repeat == REPEAT_WEEKDAYS || tm.repeat == REPEAT_WEEKENDS -> "alarm"
        else -> "calendar"
    }
    val p = ReminderParseResult(
        action = action, at = tm.at, repeat = tm.repeat, title = title, confirmText = "", confirmJa = "", lang = lang,
        hour = tm.hour, minute = tm.minute, daysOfWeek = tm.daysOfWeek.toList(), monthDay = tm.monthDay,
        relativeSec = tm.relativeSec, schedule = schedule, reason = tm.reason, rawTime = tm.raw,
    )
    nlBuildConfirm(p, nowMs, zone)
    return p
}

/** 纯函数入口：解析一句话 → {action, at, repeat, title, confirmText, ...} */
fun parseReminderText(
    input: String,
    nowMs: Long = System.currentTimeMillis(),
    zone: ZoneId = ZoneId.systemDefault(),
): ReminderParseResult = nlParseInternal(nlNormalize(input), nowMs, zone)

/** 时区/本地日期辅助（测试与文档用）：本地时间 yyyy-mm-dd hh:mm */
fun nlLocalText(ms: Long, zone: ZoneId = ZoneId.systemDefault()): String {
    val d = Instant.ofEpochMilli(ms).atZone(zone)
    return "${d.year}-${nlPad2(d.monthValue)}-${nlPad2(d.dayOfMonth)} ${nlPad2(d.hour)}:${nlPad2(d.minute)}"
}

/**
 * 重复规则的下一次触发（严格晚于 [afterMs]）。Android 端「触发后重排下一次」用的纯函数。
 *  - 每日 / 工作日 / 周末 / 每周（daysOfWeek 1=周一…7=周日）：从 after 当天起最多找 8 天；
 *  - 每月（monthDay）：最多往后找 24 个月，跳过没有该日的月份；
 *  - 非重复 / 非法字段返回 null。
 */
fun nextTriggerAfter(
    repeat: String,
    hour: Int,
    minute: Int,
    daysOfWeek: List<Int>,
    monthDay: Int,
    afterMs: Long,
    zone: ZoneId = ZoneId.systemDefault(),
): Long? {
    if (repeat == REPEAT_NONE) return null
    if (hour !in 0..23 || minute !in 0..59) return null
    val d = nlLocalDate(afterMs, zone)
    if (repeat == REPEAT_MONTHLY) {
        if (monthDay !in 1..31) return null
        val ym0 = YearMonth.from(d)
        for (addM in 0..24) {
            val ym = ym0.plusMonths(addM.toLong())
            if (monthDay > ym.lengthOfMonth()) continue
            val cand = ym.atDay(monthDay).atTime(hour, minute, 0, 0).atZone(zone).toInstant().toEpochMilli()
            if (cand > afterMs) return cand
        }
        return null
    }
    val days = when (repeat) {
        REPEAT_DAILY -> null
        REPEAT_WEEKLY, REPEAT_WEEKDAYS, REPEAT_WEEKENDS -> daysOfWeek.toSet()
        else -> return null
    }
    for (add in 0..7) {
        val day = d.plusDays(add.toLong())
        if (days != null && days.isNotEmpty() && day.dayOfWeek.value !in days) continue
        val cand = day.atTime(hour, minute, 0, 0).atZone(zone).toInstant().toEpochMilli()
        if (cand > afterMs) return cand
    }
    return null
}
